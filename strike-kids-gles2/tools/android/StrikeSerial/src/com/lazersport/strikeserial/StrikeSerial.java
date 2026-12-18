package com.lazersport.strikeserial;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.hardware.usb.UsbConstants;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbEndpoint;
import android.hardware.usb.UsbInterface;
import android.hardware.usb.UsbManager;
import android.os.Build;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;
import android.view.View;

import org.godotengine.godot.Godot;
import org.godotengine.godot.plugin.GodotPlugin;
import org.godotengine.godot.plugin.UsedByGodot;

import java.io.IOException;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import javax.microedition.khronos.opengles.GL10;

/**
 * ARDUINO PELO USB DA TV BOX (Strike Kids): os 5 sensores da pista, o botão
 * de configuração e a trava (porta) passam pelo Arduino, ligado no USB.
 *
 * Driver próprio, sem biblioteca de fora (nada de JitPack): o APK pronto e
 * o do GERAR_APK levam tudo. Chips que ele conhece:
 *   - CDC/ACM: Arduino Uno, Mega, Leonardo, Micro, Nano Every originais e
 *     os chips CH9102 (qualquer aparelho de classe CDC);
 *   - CH340 / CH341: Arduino Nano e Uno "clone" (o mais comum);
 *   - FTDI FT232R / FT231X: Nano original antigo;
 *   - CP2102 / CP2104 (Silicon Labs).
 * Sempre 8N1. (9.0) SEM DTR/RTS nos Arduinos que reiniciam com eles (Nano,
 * Uno, Mega - CH340, FTDI, CP2102 e o 16U2): abrir a serial NÃO reinicia o
 * Arduino. Antes cada vez que o jogo conectava o Arduino reiniciava; no
 * reinício (bootloader) o pino do relé fica solto um instante e a trava
 * podia estalar - a porta "abria e fechava" sozinha e saía de sincronia.
 * Agora o Arduino nunca reinicia pelo jogo: guarda na memória onde a porta
 * está e responde PONG ao PING (o jogo se apresenta assim). Só as placas
 * com USB próprio (Leonardo, Micro, Pro Micro), que não reiniciam com o DTR
 * e só mandam dados com ele, continuam com DTR ligado.
 *
 * Permissão USB: pedir_permissao() abre a janela do Android; a atividade
 * de encaixe (StrikeArduinoAtivo) com o filtro dos Arduinos faz o Android
 * oferecer "Usar por padrão" — marcada uma vez, fica guardada.
 *
 * EDIÇÃO GLES2: plugin Android v1 do Godot 3.6.3 (meta-data
 * "org.godotengine.plugin.v1.StrikeSerial" no manifesto; o APK é montado por
 * tools/android/montar_apk.sh). Mesmos nomes, argumentos e retornos da
 * versão Godot 4 (só String, int, boolean e void: o JNI do 3.6.3 converte
 * todos eles do mesmo jeito).
 *
 * GDScript:  var s = Engine.get_singleton("StrikeSerial")
 *   s.listar()             "nome|VID:PID|tipo|permissão(1/0)|produto" por linha
 *   s.pedir_permissao(n)   janela do Android (uma por vez)
 *   s.abrir(n, 9600)       abre em segundo plano; s.estado() diz como foi
 *   s.estado()             fechada | abrindo | aberta | erro
 *   s.ler()                linhas completas que chegaram (separadas por \n)
 *   s.escrever("PING")     manda uma linha (o \n vai junto)
 *   s.fechar(); s.erro(); s.relatorio()
 *   s.tela()               "1920x1080|1280x720": a tela da TV e a imagem do jogo
 *   s.definir_tela(720)    a imagem do jogo com 720 linhas, esticada pela
 *                          própria TV Box (0 = a da tela); fica guardada
 *                          (TelaDaTv: o Android já abre o jogo assim)
 *   s.definir_quadros(2)   cada quadro por 2 batidas da TV: 30 travados
 *                          (1 = 60; QuadrosDaTv)
 *   s.tela_inicial()       "jogo" (a TV abre o jogo sozinha ao ligar),
 *                          "escolher" ou "outra|Nome" (InicioDaTv)
 *   s.escolher_tela_inicial()  abre a escolha da tela inicial do Android
 *   s.pedir_tela_inicial() o mesmo, pedido pelo jogo na tela de espera
 *                          (só as janelas de escolha do Android)
 *   s.sair_para_tv()       abre a tela inicial da própria TV (o nome dela)
 * Tudo também vai para o logcat com a etiqueta "StrikeSerial".
 */
public class StrikeSerial extends GodotPlugin {

	private static final String TAG = "StrikeSerial";
	private static final String ACAO_USB = "com.lazersport.strikeserial.PERMISSAO_USB";
	private static final int FLAG_MUTABLE = 0x02000000; // PendingIntent.FLAG_MUTABLE (Android 12+)
	private static final int TEMPO_LEITURA_MS = 200;
	private static final Charset ASCII = Charset.forName("US-ASCII");

	private final ExecutorService trabalho = Executors.newSingleThreadExecutor();
	private final ExecutorService escritor = Executors.newSingleThreadExecutor();
	private final SerialUtil.Linhas linhas = new SerialUtil.Linhas(200);
	private final StringBuilder diario = new StringBuilder();
	private final Set<Integer> pedidos = new HashSet<Integer>();
	private UsbManager usb;

	private volatile String lista = "";
	private volatile long listadaEm = 0;
	private volatile boolean listando = false;
	private volatile String estado = "fechada";
	private volatile String erro = "";
	private volatile Porta porta;
	private volatile int geracao = 0;
	private volatile Thread leitor;
	private volatile long permissaoDesde = 0;
	private volatile long bytesRx = 0;
	private volatile long bytesTx = 0;
	private volatile int baudAtual = 0;

	public StrikeSerial(Godot godot) {
		super(godot);
	}

	@Override
	public String getPluginName() {
		return "StrikeSerial";
	}

	private void anotar(String s) {
		try {
			Log.i(TAG, s);
		} catch (Throwable ignored) {
		}
		synchronized (diario) {
			if (diario.length() > 4000) {
				diario.delete(0, diario.length() - 2000);
			}
			diario.append(SystemClock.elapsedRealtime() / 1000).append("s ").append(s).append('\n');
		}
	}

	private UsbManager usb() {
		if (usb == null) {
			Activity a = getActivity();
			if (a != null) {
				usb = (UsbManager) a.getSystemService(Context.USB_SERVICE);
			}
		}
		return usb;
	}

	// ------------------------------------------------------------ listar
	/** Que chip é este aparelho? null = não é uma porta serial conhecida. */
	static String tipoDe(UsbDevice d) {
		int vid = d.getVendorId();
		int pid = d.getProductId();
		if (vid == 0x1A86 && (pid == 0x7523 || pid == 0x5523 || pid == 0x7522)) {
			return "ch34x";
		}
		if (vid == 0x0403) {
			return "ftdi";
		}
		if (vid == 0x10C4 && (pid == 0xEA60 || pid == 0xEA70 || pid == 0xEA71 || pid == 0xEA80)) {
			return "cp210x";
		}
		for (int i = 0; i < d.getInterfaceCount(); i++) {
			int c = d.getInterface(i).getInterfaceClass();
			if (c == UsbConstants.USB_CLASS_CDC_DATA || c == UsbConstants.USB_CLASS_COMM) {
				return "cdc";
			}
		}
		return null;
	}

	private String listarAgora() {
		UsbManager m = usb();
		if (m == null) {
			return "";
		}
		StringBuilder sb = new StringBuilder();
		HashMap<String, UsbDevice> todos = m.getDeviceList();
		for (UsbDevice d : todos.values()) {
			String tipo = tipoDe(d);
			if (tipo == null) {
				continue;
			}
			String produto = "";
			try {
				if (Build.VERSION.SDK_INT >= 21 && d.getProductName() != null) {
					produto = d.getProductName().replace('|', '/').replace('\n', ' ');
				}
			} catch (Throwable ignored) {
				// sem permissão alguns Android não deixam ler o nome
			}
			sb.append(d.getDeviceName()).append('|')
					.append(String.format("%04X:%04X", d.getVendorId(), d.getProductId())).append('|')
					.append(tipo).append('|')
					.append(m.hasPermission(d) ? "1" : "0").append('|')
					.append(produto).append('\n');
		}
		return sb.toString();
	}

	/**
	 * As portas seriais no USB. A lista vem pronta (é refeita em segundo
	 * plano, no máximo a cada 1 s): o jogo nunca espera o USB.
	 */
	@UsedByGodot
	public String listar() {
		long agora = SystemClock.elapsedRealtime();
		if (!listando && agora - listadaEm > 1000) {
			listando = true;
			trabalho.execute(new Runnable() {
				@Override
				public void run() {
					try {
						lista = listarAgora();
					} catch (Throwable t) {
						anotar("erro ao listar o usb: " + t.getMessage());
					} finally {
						listadaEm = SystemClock.elapsedRealtime();
						listando = false;
					}
				}
			});
		}
		return lista;
	}

	// ------------------------------------------------------------ permissão
	/** A janela "Permitir que o Strike Kids acesse o dispositivo USB?" está aberta? */
	@UsedByGodot
	public boolean permissao_pendente() {
		long desde = permissaoDesde;
		return desde != 0 && SystemClock.elapsedRealtime() - desde < 30000;
	}

	@UsedByGodot
	public String pedir_permissao(String nome) {
		final Activity a = getActivity();
		if (a == null) {
			return "tela ainda nao disponivel";
		}
		// uma janela do Android vai abrir: o guarda (StrikeSempre) não traz o jogo por cima dela
		InicioDaTv.pausarGuarda(a, 40000);
		UsbManager m = usb();
		final UsbDevice d = m != null ? m.getDeviceList().get(nome) : null;
		if (d == null) {
			return "aparelho nao encontrado";
		}
		if (m.hasPermission(d)) {
			return "ok";
		}
		if (permissao_pendente()) {
			return "janela de permissao aberta";
		}
		permissaoDesde = SystemClock.elapsedRealtime();
		synchronized (pedidos) {
			pedidos.add(d.getDeviceId());
		}
		anotar("pedindo permissao usb de " + d.getDeviceName());
		a.runOnUiThread(new Runnable() {
			@Override
			public void run() {
				try {
					Intent it = new Intent(ACAO_USB);
					it.setPackage(a.getPackageName());
					int flags = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 31 ? FLAG_MUTABLE : 0);
					PendingIntent pi = PendingIntent.getBroadcast(a, 7400 + d.getDeviceId(), it, flags);
					usb().requestPermission(d, pi);
				} catch (Throwable t) {
					permissaoDesde = 0;
					anotar("pedido de permissao falhou: " + t.getMessage());
				}
			}
		});
		return "pedido";
	}

	// ------------------------------------------------------------ abrir
	@UsedByGodot
	public String estado() {
		return estado;
	}

	@UsedByGodot
	public String erro() {
		return erro;
	}

	/** Abre a porta em segundo plano (o jogo acompanha por estado()). */
	@UsedByGodot
	public void abrir(final String nome, final int baud) {
		fechar();
		final int g = geracao;
		estado = "abrindo";
		erro = "";
		trabalho.execute(new Runnable() {
			@Override
			public void run() {
				abrirAgora(nome, baud, g);
			}
		});
	}

	private void falhar(int g, String motivo) {
		anotar(motivo);
		if (g == geracao) {
			erro = motivo;
			estado = "erro";
		}
	}

	private void abrirAgora(String nome, int baud, int g) {
		// a leitura da porta anterior termina antes (o USB não abre duas vezes)
		Thread antigo = leitor;
		if (antigo != null) {
			try {
				antigo.join(1500);
			} catch (InterruptedException ignored) {
			}
		}
		if (g != geracao) {
			return;
		}
		UsbManager m = usb();
		UsbDevice d = m != null ? m.getDeviceList().get(nome) : null;
		if (d == null) {
			falhar(g, "o aparelho saiu do USB");
			return;
		}
		if (!m.hasPermission(d)) {
			falhar(g, "sem permissao USB (aceite a janela do Android)");
			return;
		}
		synchronized (pedidos) {
			pedidos.remove(d.getDeviceId());
		}
		permissaoDesde = 0;
		String tipo = tipoDe(d);
		UsbDeviceConnection c = m.openDevice(d);
		if (c == null) {
			falhar(g, "o Android recusou abrir o USB");
			return;
		}
		Porta p;
		if ("ch34x".equals(tipo)) {
			p = new Ch34x(d, c);
		} else if ("ftdi".equals(tipo)) {
			p = new Ftdi(d, c);
		} else if ("cp210x".equals(tipo)) {
			p = new Cp210x(d, c);
		} else {
			p = new Cdc(d, c);
		}
		try {
			p.abrir(baud);
		} catch (Throwable t) {
			p.fechar();
			falhar(g, "falha ao abrir " + p.tipo() + ": " + t.getMessage());
			return;
		}
		if (g != geracao) {
			p.fechar();
			return;
		}
		linhas.limpar();
		porta = p;
		baudAtual = baud;
		estado = "aberta";
		erro = "";
		anotar("aberta: " + p.tipo() + " " + String.format("%04X:%04X", d.getVendorId(), d.getProductId()) + " a " + baud);
		final Porta pp = p;
		final int gg = g;
		Thread t = new Thread(new Runnable() {
			@Override
			public void run() {
				ler(pp, gg);
			}
		}, "StrikeSerial-leitura");
		t.setDaemon(true);
		leitor = t;
		t.start();
	}

	/** Lê sem parar (numa linha de execução própria) até fechar ou sair do USB. */
	private void ler(Porta p, int g) {
		byte[] buf = new byte[p.tamanhoLeitura()];
		int erradas = 0;
		long conferiu = SystemClock.uptimeMillis();
		try {
			while (g == geracao) {
				long t0 = SystemClock.uptimeMillis();
				int n = p.ler(buf, TEMPO_LEITURA_MS);
				long agora = SystemClock.uptimeMillis();
				if (n > 0) {
					bytesRx += n;
					linhas.receber(buf, 0, n);
					erradas = 0;
				} else if (n < 0 && agora - t0 < TEMPO_LEITURA_MS / 4) {
					// erro na hora (não é o tempo-limite da leitura)
					if (++erradas > 25) {
						falhar(g, "o USB parou de responder");
						break;
					}
					SystemClock.sleep(10);
				} else if (n == 0 && agora - t0 < 2) {
					// chip que devolve "nada" na hora (sem esperar): não gira em
					// falso tomando um processador inteiro da TV
					SystemClock.sleep(4);
				}
				if (agora - conferiu > 1000) {
					conferiu = agora;
					UsbManager m = usb();
					if (m != null && !m.getDeviceList().containsKey(p.dispositivo.getDeviceName())) {
						falhar(g, "o Arduino saiu do USB");
						break;
					}
				}
			}
		} catch (Throwable t) {
			falhar(g, "erro na leitura: " + t.getMessage());
		} finally {
			p.fechar();
			if (porta == p) {
				porta = null;
			}
		}
	}

	@UsedByGodot
	public String ler() {
		return linhas.tirar();
	}

	@UsedByGodot
	public boolean escrever(String linha) {
		final Porta p = porta;
		if (p == null || !"aberta".equals(estado)) {
			return false;
		}
		final byte[] dados = (linha.trim() + "\n").getBytes(ASCII);
		escritor.execute(new Runnable() {
			@Override
			public void run() {
				int n = p.escrever(dados, 500);
				if (n < 0) {
					anotar("falha ao escrever no usb");
				} else {
					bytesTx += n;
				}
			}
		});
		return true;
	}

	@UsedByGodot
	public void fechar() {
		geracao++;
		Porta p = porta;
		porta = null;
		estado = "fechada";
		linhas.limpar();
		if (p != null && leitor == null) {
			p.fechar();
		}
	}

	@Override
	public void onMainDestroy() {
		InicioDaTv.naFrente = false;
		fechar();
	}

	@Override
	public void onMainResume() {
		Activity a = getActivity();
		if (a != null) {
			InicioDaTv.jogoNaFrente(a);
			// o guarda: a TV ligada pelo controle ou outra tela por cima - o jogo volta
			StrikeSempre.comecar(a.getApplicationContext());
		}
	}

	/** Uma tela do Android vai abrir (instalação): o guarda espera "ms". */
	@UsedByGodot
	public void pausar_guarda(int ms) {
		Activity a = getActivity();
		if (a != null) {
			InicioDaTv.pausarGuarda(a, ms);
		}
	}

	private static volatile boolean preparado = false;

	/**
	 * O JOGO SE PREPARA SOZINHO (como o Dragon Bowling), uma vez por abertura,
	 * chamado pelo jogo na tela de espera (ninguém jogando): com o adb da
	 * própria TV ligado (Depuração USB - em muitas TV Box ele já vem ligado),
	 * escolhe o jogo como tela inicial, liga o serviço de abrir ao ligar e o
	 * "Sobrepor", sem ninguém apertar nada (AdbDaTv). Se ainda faltar: no
	 * Android 7/9 a janela de escolha da tela inicial; no 10+ o "Sobrepor".
	 * Devolve na hora ("pedido"); o resto roda numa linha separada.
	 */
	@UsedByGodot
	public String preparar_sozinho() {
		final Activity a = getActivity();
		if (a == null || preparado) {
			return "";
		}
		preparado = true;
		final Context app = a.getApplicationContext();
		new Thread(new Runnable() {
			@Override
			public void run() {
				String r = "erro";
				// o "Permitir depuração" pode aparecer: o guarda espera
				InicioDaTv.pausarGuarda(app, 3 * 60000L);
				try {
					r = InicioDaTv.prepararPeloAdb(app);
				} catch (Throwable t) {
					anotar("pelo adb: " + t);
				}
				anotar("tela inicial pelo adb: " + r);
				a.runOnUiThread(new Runnable() {
					@Override
					public void run() {
						depoisDoAdb(a);
					}
				});
			}
		}, "StrikeAdb").start();
		return "pedido";
	}

	/** Depois do adb da TV: se a TV ainda não abre o jogo, o pedido de sempre. */
	private void depoisDoAdb(Activity a) {
		try {
			if (a.isFinishing() || !InicioDaTv.telaDoJogoLigada(a) || InicioDaTv.estado(a).equals("jogo")) {
				return;
			}
			InicioDaTv.pausarGuarda(a, 3 * 60000L);
			if (Build.VERSION.SDK_INT >= 29) {
				// Android 10+: como um app de auto start, o "Sobrepor a outros apps"
				if (!InicioDaTv.podeAbrirDeFundo(a)) {
					anotar("pedindo 'Sobrepor a outros apps': " + InicioDaTv.pedirSobrepor(a));
				}
			} else {
				// TV Box Android 7/9: a janela de escolha da tela inicial (só ela)
				anotar("a TV ainda não abre o jogo: " + InicioDaTv.escolher(a, true));
			}
		} catch (Throwable t) {
			anotar("tela inicial: " + t);
		}
	}

	@Override
	public void onMainPause() {
		InicioDaTv.naFrente = false;
	}

	// ------------------------------------------------------------ tela
	/** Logo depois de a vista do Godot nascer, antes da tela dela existir. */
	@Override
	public View onMainCreate(Activity activity) {
		try {
			int alt = TelaDaTv.lerAltura(activity);
			if (alt > 0) {
				TelaDaTv.aplicar(activity, getGodot().getRenderView(), alt);
			}
		} catch (Throwable t) {
			anotar("tela: " + t);
		}
		// a TV voltando da espera (ligada pelo controle) reinicia o jogo
		InicioDaTv.ouvirTela(activity);
		return null;
	}

	@UsedByGodot
	public void definir_quadros(int batidas) {
		Activity a = getActivity();
		if (a != null) {
			QuadrosDaTv.definir(a, batidas);
		}
	}

	/** (processo do desenho) o quadro está pronto e vai para a tela. */
	@Override
	public void onGLDrawFrame(GL10 gl) {
		if (!prioridadeFeita) {
			prioridadeFeita = true;
			priorizarJogo();
		}
		QuadrosDaTv.antesDeTrocar();
	}

	private boolean prioridadeFeita = false;

	/**
	 * (9.0) O JOGO NA FRENTE DO PROCESSADOR: no Godot o jogo inteiro (física,
	 * scripts e desenho) roda nesta linha de execução (a do GLSurfaceView),
	 * que nasce com prioridade NORMAL - qualquer coisa em segundo plano na
	 * TV Box (a câmera, o sistema, outro app) dividia o processador com ela
	 * e o jogo dava uma "lentidão do nada". Ela passa a ter a prioridade que
	 * o próprio Android dá à linha que desenha a tela dos apps (DISPLAY). E,
	 * na TV Box que tem, o modo de desempenho constante (sem o processador
	 * subir e descer de velocidade no meio da partida).
	 */
	private void priorizarJogo() {
		try {
			android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DISPLAY);
			anotar("linha do jogo com prioridade DISPLAY");
		} catch (Throwable t) {
			anotar("prioridade: " + t);
		}
		final Activity a = getActivity();
		if (a == null || Build.VERSION.SDK_INT < 24) {
			return;
		}
		a.runOnUiThread(new Runnable() {
			@Override
			public void run() {
				try {
					android.os.PowerManager pm = (android.os.PowerManager) a.getSystemService(Context.POWER_SERVICE);
					if (pm != null && pm.isSustainedPerformanceModeSupported()) {
						a.getWindow().setSustainedPerformanceMode(true);
						anotar("modo de desempenho constante ligado");
					}
				} catch (Throwable t) {
					anotar("desempenho constante: " + t);
				}
			}
		});
	}

	@UsedByGodot
	public String tela() {
		Activity a = getActivity();
		if (a == null) {
			return "";
		}
		try {
			return TelaDaTv.descrever(a, getGodot().getRenderView());
		} catch (Throwable t) {
			return "";
		}
	}

	@UsedByGodot
	public void definir_tela(final int altura) {
		final Activity a = getActivity();
		if (a == null) {
			return;
		}
		TelaDaTv.guardarAltura(a, altura);
		runOnUiThread(new Runnable() {
			@Override
			public void run() {
				try {
					TelaDaTv.aplicar(a, getGodot().getRenderView(), altura);
				} catch (Throwable t) {
					anotar("tela: " + t);
				}
			}
		});
	}

	// ------------------------------------------------------------ tela inicial
	/** A TV abre o jogo sozinha ao ligar? "jogo", "escolher" ou "outra|Nome" ("" = sem resposta). */
	@UsedByGodot
	public String tela_inicial() {
		Activity a = getActivity();
		if (a == null) {
			return "";
		}
		try {
			return InicioDaTv.estado(a);
		} catch (Throwable t) {
			anotar("tela inicial: " + t);
			return "";
		}
	}

	/** Abre a escolha da tela inicial do Android (o que abriu: InicioDaTv.escolher). */
	@UsedByGodot
	public String escolher_tela_inicial() {
		Activity a = getActivity();
		if (a == null) {
			return "";
		}
		// uma janela do Android vai abrir: o guarda (StrikeSempre) não traz o jogo por cima dela
		InicioDaTv.pausarGuarda(a, 180000);
		try {
			// (a TV tinha sido devolvida: o abrir ao ligar volta)
			InicioDaTv.religar(a);
			return InicioDaTv.escolher(a, false);
		} catch (Throwable t) {
			anotar("tela inicial: " + t);
			return "";
		}
	}

	/** DEVOLVER A TV: o jogo para de abrir sozinho ("ok" = a tela da TV abriu). */
	@UsedByGodot
	public String devolver_tv() {
		Activity a = getActivity();
		if (a == null) {
			return "";
		}
		try {
			return InicioDaTv.devolverTv(a);
		} catch (Throwable t) {
			anotar("devolver: " + t);
			return "";
		}
	}

	/** O abrir ao ligar está ligado? (false = a TV foi devolvida no menu do operador) */
	@UsedByGodot
	public boolean abre_ao_ligar_ligado() {
		Activity a = getActivity();
		return a == null || InicioDaTv.telaDoJogoLigada(a);
	}

	/** O jogo pedindo sozinho (tela de espera): só as janelas de escolha do Android. */
	@UsedByGodot
	public String pedir_tela_inicial() {
		Activity a = getActivity();
		if (a == null) {
			return "";
		}
		// uma janela do Android vai abrir: o guarda (StrikeSempre) não traz o jogo por cima dela
		InicioDaTv.pausarGuarda(a, 180000);
		try {
			return InicioDaTv.escolher(a, true);
		} catch (Throwable t) {
			anotar("tela inicial: " + t);
			return "";
		}
	}

	/** O "Arduino automático" (StrikeAutoOk) está ligado na acessibilidade? */
	/**
	 * (13) Quando a TV Box ligou: "<número da ligada>|<segundos desde que
	 * ligou>". O número muda a cada vez que ela liga (boot_count do Android;
	 * sem ele, a hora em que ligou) - o jogo avisa o Arduino UMA vez por
	 * ligada que a trava está fechada (PORTA:LIGOU).
	 */
	@UsedByGodot
	public String ligada() {
		long seg = SystemClock.elapsedRealtime() / 1000;
		long id = -1;
		Activity a = getActivity();
		if (a != null) {
			try {
				id = Settings.Global.getInt(a.getContentResolver(), "boot_count", -1);
			} catch (Throwable ignored) {
			}
		}
		// (sem o boot_count: -1 - a hora da TV Box sem internet volta para a
		// mesma data a cada vez que liga e não serve para contar as ligadas)
		return id + "|" + seg;
	}

	@UsedByGodot
	public boolean auto_ok_ligado() {
		Activity a = getActivity();
		return a != null && StrikeAutoOk.ligado(a);
	}

	/** INSTALAÇÃO (alguém apertou OK): os ajustes de acessibilidade ("ajustes" ou ""). */
	@UsedByGodot
	public String pedir_auto_ok() {
		Activity a = getActivity();
		if (a == null) {
			return "";
		}
		// uma janela do Android vai abrir: o guarda (StrikeSempre) não traz o jogo por cima dela
		InicioDaTv.pausarGuarda(a, 180000);
		// Android 11+: direto na página do serviço (só falta tocar em ligar)
		try {
			android.content.Intent d = new android.content.Intent("android.settings.ACCESSIBILITY_DETAILS_SETTINGS");
			d.putExtra(android.content.Intent.EXTRA_COMPONENT_NAME,
					new android.content.ComponentName(a, StrikeAutoOk.class).flattenToString());
			d.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
			if (d.resolveActivity(a.getPackageManager()) != null) {
				a.startActivity(d);
				return "servico";
			}
		} catch (Throwable ignored) {
		}
		try {
			android.content.Intent i = new android.content.Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS);
			i.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
			a.startActivity(i);
			return "ajustes";
		} catch (Throwable t) {
			anotar("acessibilidade: " + t);
			return "";
		}
	}

	/** A versão do Android (API: 33 = Android 13 - a partir dela, a permissão das notificações). */
	@UsedByGodot
	public int api() {
		return Build.VERSION.SDK_INT;
	}

	/** INSTALAÇÃO: o que falta para abrir sozinho ao ligar ("inicio", "sobrepor"; "" = nada). */
	@UsedByGodot
	public String falta_ao_ligar() {
		Activity a = getActivity();
		if (a == null) {
			return "";
		}
		try {
			return InicioDaTv.falta(a);
		} catch (Throwable t) {
			anotar("instalacao: " + t);
			return "";
		}
	}

	/** INSTALAÇÃO (alguém apertou OK): a página "sobrepor a outros apps" ("ajustes" ou ""). */
	@UsedByGodot
	public String pedir_sobrepor() {
		Activity a = getActivity();
		if (a == null) {
			return "";
		}
		// uma janela do Android vai abrir: o guarda (StrikeSempre) não traz o jogo por cima dela
		InicioDaTv.pausarGuarda(a, 180000);
		try {
			return InicioDaTv.pedirSobrepor(a);
		} catch (Throwable t) {
			anotar("instalacao: " + t);
			return "";
		}
	}

	/** Abre a tela inicial da própria TV: o nome dela, "config" (os ajustes) ou "". */
	@UsedByGodot
	public String sair_para_tv() {
		Activity a = getActivity();
		if (a == null) {
			return "";
		}
		try {
			return InicioDaTv.sairParaTv(a);
		} catch (Throwable t) {
			anotar("sair para a TV: " + t);
			return "";
		}
	}

	@Override
	public void onMainActivityResult(int pedido, int resultado, Intent dados) {
		Activity a = getActivity();
		if (pedido == InicioDaTv.PEDIDO_PAPEL && a != null) {
			try {
				InicioDaTv.depoisDoPapel(a, resultado);
			} catch (Throwable t) {
				anotar("tela inicial: " + t);
			}
		}
	}

	// ------------------------------------------------------------ relatório
	/** O que o Android enxerga no USB e o que esta ponte fez (menu do operador). */
	@UsedByGodot
	public String relatorio() {
		StringBuilder sb = new StringBuilder();
		sb.append("Android ").append(Build.VERSION.RELEASE).append(" (API ").append(Build.VERSION.SDK_INT).append(")\n");
		UsbManager m = usb();
		if (m == null) {
			sb.append("USB: indisponivel\n");
		} else {
			HashMap<String, UsbDevice> todos = m.getDeviceList();
			sb.append("Aparelhos USB: ").append(todos.size()).append('\n');
			for (UsbDevice d : todos.values()) {
				StringBuilder classes = new StringBuilder();
				for (int i = 0; i < d.getInterfaceCount(); i++) {
					if (i > 0) {
						classes.append(',');
					}
					classes.append(d.getInterface(i).getInterfaceClass());
				}
				String tipo = tipoDe(d);
				sb.append(String.format("  %04X:%04X classe %s", d.getVendorId(), d.getProductId(), classes))
						.append(tipo != null ? " SERIAL(" + tipo + ")" : "")
						.append(m.hasPermission(d) ? " permitido" : " sem permissao").append('\n');
			}
		}
		Porta p = porta;
		sb.append("Porta: ").append(estado);
		if (p != null) {
			sb.append(" ").append(p.tipo()).append(" a ").append(baudAtual);
		}
		sb.append(" | recebidos ").append(bytesRx).append(" bytes, enviados ").append(bytesTx).append('\n');
		if (erro.length() > 0) {
			sb.append("Erro: ").append(erro).append('\n');
		}
		synchronized (diario) {
			sb.append(diario);
		}
		return sb.toString();
	}

	// ------------------------------------------------------------ chips
	private static UsbEndpoint[] pontas(UsbInterface it) {
		UsbEndpoint entrada = null;
		UsbEndpoint saida = null;
		for (int i = 0; i < it.getEndpointCount(); i++) {
			UsbEndpoint e = it.getEndpoint(i);
			if (e.getType() != UsbConstants.USB_ENDPOINT_XFER_BULK) {
				continue;
			}
			if (e.getDirection() == UsbConstants.USB_DIR_IN) {
				if (entrada == null) {
					entrada = e;
				}
			} else if (saida == null) {
				saida = e;
			}
		}
		return new UsbEndpoint[] { entrada, saida };
	}

	/** Uma porta serial aberta num chip. */
	abstract static class Porta {
		final UsbDevice dispositivo;
		final UsbDeviceConnection con;
		final List<UsbInterface> reservadas = new ArrayList<UsbInterface>();
		UsbEndpoint entrada;
		UsbEndpoint saida;

		Porta(UsbDevice d, UsbDeviceConnection c) {
			dispositivo = d;
			con = c;
		}

		abstract String tipo();

		abstract void abrir(int baud) throws IOException;

		void reservar(UsbInterface it) throws IOException {
			if (!con.claimInterface(it, true)) {
				throw new IOException("nao consegui reservar a interface " + it.getId());
			}
			reservadas.add(it);
		}

		void pontasDe(UsbInterface it) throws IOException {
			UsbEndpoint[] p = pontas(it);
			entrada = p[0];
			saida = p[1];
			if (entrada == null || saida == null) {
				throw new IOException("sem os canais de dados (bulk)");
			}
		}

		int tamanhoLeitura() {
			return Math.max(64, entrada.getMaxPacketSize());
		}

		int ler(byte[] buf, int tempoMs) {
			return con.bulkTransfer(entrada, buf, buf.length, tempoMs);
		}

		int escrever(byte[] dados, int tempoMs) {
			return con.bulkTransfer(saida, dados, dados.length, tempoMs);
		}

		int controle(int tipo, int pedido, int valor, int indice, byte[] dados) {
			return con.controlTransfer(tipo, pedido, valor, indice, dados, dados == null ? 0 : dados.length, 1000);
		}

		void exigir(int tipo, int pedido, int valor, int indice, byte[] dados) throws IOException {
			if (controle(tipo, pedido, valor, indice, dados) < 0) {
				throw new IOException(String.format("pedido 0x%02X falhou", pedido));
			}
		}

		void fechar() {
			for (UsbInterface it : reservadas) {
				try {
					con.releaseInterface(it);
				} catch (Throwable ignored) {
				}
			}
			reservadas.clear();
			try {
				con.close();
			} catch (Throwable ignored) {
			}
		}
	}

	/** CDC/ACM: Arduinos originais (Uno, Mega, Leonardo...) e CH9102. */
	/**
	 * Placa com USB próprio (ATmega32U4/SAMD: Leonardo, Micro, Pro Micro,
	 * Zero)? Ela não reinicia com o DTR e só manda dados com ele ligado. As
	 * outras (Uno/Mega com 16U2, Nano Every) reiniciariam: DTR desligado.
	 */
	static boolean usbProprio(UsbDevice d) {
		int v = d.getVendorId();
		int p = d.getProductId();
		if (v == 0x1B4F || v == 0x239A) {
			return true;   // SparkFun / Adafruit (32U4 e SAMD)
		}
		return (v == 0x2341 || v == 0x2A03) && ((p & 0x8000) != 0 || p == 0x0036 || p == 0x0037);
	}

	static final class Cdc extends Porta {
		Cdc(UsbDevice d, UsbDeviceConnection c) {
			super(d, c);
		}

		@Override
		String tipo() {
			return "cdc";
		}

		@Override
		void abrir(int baud) throws IOException {
			UsbInterface ctrl = null;
			UsbInterface dados = null;
			for (int i = 0; i < dispositivo.getInterfaceCount(); i++) {
				UsbInterface it = dispositivo.getInterface(i);
				if (it.getInterfaceClass() == UsbConstants.USB_CLASS_COMM && ctrl == null) {
					ctrl = it;
				} else if (it.getInterfaceClass() == UsbConstants.USB_CLASS_CDC_DATA && dados == null) {
					dados = it;
				}
			}
			if (dados == null) {
				// alguns aparelhos põem tudo numa interface só
				for (int i = 0; i < dispositivo.getInterfaceCount() && dados == null; i++) {
					UsbEndpoint[] p = pontas(dispositivo.getInterface(i));
					if (p[0] != null && p[1] != null) {
						dados = dispositivo.getInterface(i);
					}
				}
			}
			if (dados == null) {
				throw new IOException("sem interface de dados CDC");
			}
			if (ctrl != null) {
				try {
					reservar(ctrl);
				} catch (IOException ignored) {
					// os pedidos de classe funcionam mesmo sem reservar
				}
			}
			reservar(dados);
			pontasDe(dados);
			int indice = ctrl != null ? ctrl.getId() : 0;
			// SET_LINE_CODING (8N1) e SET_CONTROL_LINE_STATE: DTR + RTS só
			// no USB próprio (Leonardo/Micro: sem DTR não mandam dados); no
			// Uno/Mega (16U2) DESLIGADOS - com eles o Arduino reiniciaria
			controle(0x21, 0x20, 0, indice, SerialUtil.cdcLinha(baud));
			controle(0x21, 0x22, usbProprio(dispositivo) ? 0x0003 : 0x0000, indice, null);
		}
	}

	/** CH340 / CH341: os Arduinos "clone" (Nano, Uno). Como o ch341.c do Linux. */
	static final class Ch34x extends Porta {
		Ch34x(UsbDevice d, UsbDeviceConnection c) {
			super(d, c);
		}

		@Override
		String tipo() {
			return "ch340";
		}

		@Override
		void abrir(int baud) throws IOException {
			UsbInterface it = dispositivo.getInterface(0);
			reservar(it);
			pontasDe(it);
			byte[] versao = new byte[2];
			int lido = controle(0xC0, 0x5F, 0, 0, versao);   // versão do chip
			int v = lido >= 1 ? (versao[0] & 0xFF) : 0x30;
			exigir(0x40, 0xA1, 0, 0, null);                   // inicia a serial
			exigir(0x40, 0x9A, 0x1312, SerialUtil.ch34xDivisor(baud), null);
			if (v >= 0x30) {
				exigir(0x40, 0x9A, 0x2518, 0x00C3, null);     // liga RX/TX, 8 bits
			}
			exigir(0x40, 0xA4, 0xFFFF, 0, null);              // DTR + RTS DESLIGADOS (o Arduino não reinicia)
		}
	}

	/** FTDI FT232R / FT231X. Cada pacote lido traz 2 bytes de estado na frente. */
	static final class Ftdi extends Porta {
		private int pacote = 64;

		Ftdi(UsbDevice d, UsbDeviceConnection c) {
			super(d, c);
		}

		@Override
		String tipo() {
			return "ftdi";
		}

		@Override
		void abrir(int baud) throws IOException {
			UsbInterface it = dispositivo.getInterface(0);
			reservar(it);
			pontasDe(it);
			pacote = Math.max(8, entrada.getMaxPacketSize());
			exigir(0x40, 0x00, 0x0000, 1, null);              // reset
			int[] div = SerialUtil.ftdiDivisor(baud);
			exigir(0x40, 0x03, div[0], div[1], null);         // baud
			exigir(0x40, 0x04, 0x0008, 1, null);              // 8N1
			controle(0x40, 0x02, 0x0000, 1, null);            // sem controle de fluxo
			controle(0x40, 0x01, 0x0300, 1, null);            // DTR + RTS DESLIGADOS (o Arduino não reinicia)
			controle(0x40, 0x09, 8, 1, null);                 // entrega a cada 8 ms
		}

		@Override
		int tamanhoLeitura() {
			return pacote;
		}

		@Override
		int ler(byte[] buf, int tempoMs) {
			int n = super.ler(buf, tempoMs);
			if (n <= 0) {
				return n;
			}
			return SerialUtil.ftdiTirarEstado(buf, n, pacote);
		}
	}

	/** Silicon Labs CP2102 / CP2104. */
	static final class Cp210x extends Porta {
		Cp210x(UsbDevice d, UsbDeviceConnection c) {
			super(d, c);
		}

		@Override
		String tipo() {
			return "cp210x";
		}

		@Override
		void abrir(int baud) throws IOException {
			UsbInterface it = dispositivo.getInterface(0);
			reservar(it);
			pontasDe(it);
			int indice = it.getId();
			exigir(0x41, 0x00, 0x0001, indice, null);         // liga a UART
			byte[] b = new byte[] { (byte) baud, (byte) (baud >> 8), (byte) (baud >> 16), (byte) (baud >> 24) };
			exigir(0x41, 0x1E, 0, indice, b);                 // baud
			exigir(0x41, 0x03, 0x0800, indice, null);         // 8N1
			controle(0x41, 0x07, 0x0300, indice, null);       // DTR + RTS DESLIGADOS (o Arduino não reinicia)
		}
	}
}
