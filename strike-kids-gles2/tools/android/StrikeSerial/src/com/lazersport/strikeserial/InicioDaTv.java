package com.lazersport.strikeserial;

import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.role.RoleManager;
import android.content.ActivityNotFoundException;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.ComponentName;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;

import org.godotengine.godot.utils.ProcessPhoenix;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.ArrayList;
import java.util.List;

/**
 * O JOGO ABRE SOZINHO AO LIGAR A TV - de qualquer jeito que ela seja ligada.
 *
 * 1. TELA INICIAL: o jogo é uma tela inicial do Android (StrikeInicioAtivo).
 *    Escolhido como a tela inicial da TV, é ele que o Android abre ao ligar
 *    na tomada, ao voltar para o início e a cada HOME. estado() diz se já é;
 *    escolher() abre a escolha do Android (o papel HOME do Android 10+, os
 *    ajustes da tela inicial ou a janela "Sempre / Só uma vez") - o jogo
 *    pede sozinho na tela de espera enquanto não for (sozinho = true).
 * 2. VOLTA DA ESPERA: desligada pelo CONTROLE, a TV não desliga de verdade
 *    (fica em espera) e nada "liga" de novo - um app de "abrir ao ligar" não
 *    percebe nada. Com o processo do jogo vivo (mesmo fechado ou atrás de
 *    outro app), ouvirTela() percebe a tela apagar e acender: depois de 10 s
 *    ou mais apagada, o jogo reinicia do zero (como ao ligar na tomada) e
 *    vem para a frente, sem a imagem travada da placa de vídeo depois da
 *    espera. Ligada na tomada, StrikeLigou também abre o jogo.
 * 3. SAÍDA DO OPERADOR: sairParaTv() abre a tela inicial da própria TV (o
 *    menu do operador, ou HOME 5 vezes seguidas - pediuParaSair()).
 * 4. LIGOU (StrikeLigou): abrirAoLigar() - a segunda garantia, para a TV
 *    que ainda não tem o jogo como tela inicial.
 *
 * NADA DAQUI ABRE SOZINHO uma tela do Android (ajustes, escolha da tela
 * inicial): na máquina sem controle remoto o jogo ficaria parado atrás dela.
 * Só a INSTALAÇÃO (com alguém apertando OK) e o menu do operador pedem.
 */
final class InicioDaTv {

	private static final String TAG = "StrikeSerial";
	static final int PEDIDO_PAPEL = 7501;
	private static final String PREFS = "strike_inicio";
	private static final int VEZES_PARA_SAIR = 5;
	private static final long JANELA_SAIR_MS = 10000;
	/** HOME só conta para sair com a TV ligada há mais disto (no boot o Android abre a tela inicial várias vezes) */
	private static final long SEM_CONTAR_AO_LIGAR_MS = 120000;
	private static final long APAGADA_PARA_REINICIAR_MS = 10000;
	private static final long ESPERA_AO_ACENDER_MS = 1500;

	private static final String CANAL = "strike_inicio";
	private static final int AVISO_ID = 7601;
	private static final int PEDIDO_AVISO = 7602;
	// (8.8) o jogo não é mais tela inicial: o aviso de "ligou" abre o jogo e
	// tenta de novo enquanto a tela da TV Box (que sobe devagar) o cobrir
	private static final long[] TENTATIVAS_MS = {0, 2500, 6000, 12000, 25000};

	private static long pedidoEm = 0;
	private static boolean pedidoSozinho = false;
	private static long apagouEm = 0;
	private static BroadcastReceiver tela;
	/** O jogo está na frente (StrikeSerial: onMainResume / onMainPause). */
	static volatile boolean naFrente = false;

	private InicioDaTv() {
	}

	private static Intent home() {
		return new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME);
	}

	/** Abre uma tela de outro app; false se a TV não tem essa tela. */
	private static boolean abrir(Context c, Intent i) {
		try {
			i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
			c.startActivity(i);
			return true;
		} catch (ActivityNotFoundException e) {
			return false;
		} catch (Throwable t) {
			Log.i(TAG, "inicio: " + t);
			return false;
		}
	}

	/** O jogo, como o lançador o abre (só traz para a frente se já está aberto). */
	static void abrirJogo(Context c) {
		Intent jogo = c.getPackageManager().getLaunchIntentForPackage(c.getPackageName());
		if (jogo != null) {
			jogo.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
			c.startActivity(jogo);
		}
	}

	// ------------------------------------------------------------ ligou
	/** O Android deixa um aviso de "ligou" abrir uma tela? (até o 9 sempre; 10+ só com "sobrepor") */
	static boolean podeAbrirDeFundo(Context c) {
		if (Build.VERSION.SDK_INT < 29) {
			return true;
		}
		try {
			return Settings.canDrawOverlays(c);
		} catch (Throwable t) {
			return false;
		}
	}

	/** A TV ligou: abre o jogo (3 tentativas) e, se não veio, o aviso que abre. */
	static void abrirAoLigar(final Context c, final BroadcastReceiver.PendingResult fim) {
		if (estado(c).equals("jogo") || !telaDoJogoLigada(c)) {
			// (TV devolvida no menu do operador: o "ligou" não abre nada)
			// o jogo é a tela inicial: o próprio Android já abriu (e ela fica
			// por baixo do jogo) - nada de abrir de novo nem de aviso
			if (fim != null) {
				fim.finish();
			}
			return;
		}
		final Handler h = new Handler(Looper.getMainLooper());
		for (int k = 0; k < TENTATIVAS_MS.length; k++) {
			final boolean ultima = k == TENTATIVAS_MS.length - 1;
			h.postDelayed(new Runnable() {
				@Override
				public void run() {
					try {
						if (!naFrente) {
							abrirJogo(c);
						}
						if (ultima && !naFrente && !podeAbrirDeFundo(c)) {
							avisar(c);
						}
					} catch (Throwable t) {
						Log.i(TAG, "inicio: ligou: " + t);
					} finally {
						if (ultima && fim != null) {
							fim.finish();
						}
					}
				}
			}, TENTATIVAS_MS[k]);
		}
	}

	/**
	 * Android 10+ sem "sobrepor a outros apps": um aviso (notificação) que
	 * abre o jogo - na tela cheia quando o Android deixa, senão no canto
	 * ("toque para abrir").
	 */
	private static void avisar(Context c) {
		if (Build.VERSION.SDK_INT < 26) {
			return;
		}
		NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
		if (nm == null) {
			return;
		}
		Intent jogo = c.getPackageManager().getLaunchIntentForPackage(c.getPackageName());
		if (jogo == null) {
			return;
		}
		jogo.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
		NotificationChannel canal = new NotificationChannel(CANAL, "Abrir o jogo ao ligar", NotificationManager.IMPORTANCE_HIGH);
		nm.createNotificationChannel(canal);
		PendingIntent pi = PendingIntent.getActivity(c, PEDIDO_AVISO, jogo,
				PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
		Notification n = new Notification.Builder(c, CANAL)
				.setSmallIcon(android.R.drawable.ic_media_play)
				.setContentTitle("Strike Kids")
				.setContentText("Toque para abrir o jogo")
				.setCategory(Notification.CATEGORY_ALARM)
				.setContentIntent(pi)
				.setFullScreenIntent(pi, true)
				.setAutoCancel(true)
				.build();
		try {
			nm.notify(AVISO_ID, n);
		} catch (Throwable t) {
			Log.i(TAG, "inicio: aviso: " + t);
		}
	}

	/** O jogo veio para a frente: o aviso de abrir some (e a saída do operador acabou). */
	static void jogoNaFrente(Context c) {
		naFrente = true;
		limparSaida(c);
		try {
			NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
			if (nm != null) {
				nm.cancel(AVISO_ID);
			}
		} catch (Throwable ignored) {
		}
	}

	// ------------------------------------------------------------ instalação
	/**
	 * O que falta para o jogo abrir sozinho e direto ao ligar, separado por
	 * vírgula: "inicio" (não é a tela inicial), "sobrepor" (Android 10+ sem
	 * "sobrepor a outros apps", e o jogo não é a tela inicial).
	 */
	static String falta(Activity a) {
		StringBuilder sb = new StringBuilder();
		boolean inicio = estado(a).equals("jogo");
		if (!inicio) {
			sb.append("inicio");
		}
		if (!inicio && !podeAbrirDeFundo(a) && telaDeSobrepor(a) != null) {
			sb.append(sb.length() > 0 ? "," : "").append("sobrepor");
		}
		return sb.toString();
	}

	private static Intent telaDeSobrepor(Context c) {
		if (Build.VERSION.SDK_INT < 23) {
			return null;
		}
		Intent i = new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + c.getPackageName()));
		if (i.resolveActivity(c.getPackageManager()) != null) {
			return i;
		}
		i = new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION);
		return i.resolveActivity(c.getPackageManager()) != null ? i : null;
	}

	/** Abre a página "sobrepor a outros apps" do jogo: "ajustes" ou "" (a TV não tem). */
	static String pedirSobrepor(Activity a) {
		Intent i = telaDeSobrepor(a);
		return i != null && abrir(a, i) ? "ajustes" : "";
	}

	// ------------------------------------------------------------ tela inicial
	/** A tela inicial que o Android abre hoje (null, ou a janela de escolha). */
	private static ResolveInfo padrao(Context c) {
		return c.getPackageManager().resolveActivity(home(), PackageManager.MATCH_DEFAULT_ONLY);
	}

	private static boolean ehCandidata(Context c, ResolveInfo ri) {
		List<ResolveInfo> todas = c.getPackageManager().queryIntentActivities(home(), PackageManager.MATCH_DEFAULT_ONLY);
		for (ResolveInfo r : todas) {
			if (r.activityInfo.packageName.equals(ri.activityInfo.packageName) && r.activityInfo.name.equals(ri.activityInfo.name)) {
				return true;
			}
		}
		return false;
	}

	/** "jogo" (a TV já abre o jogo), "escolher" (o Android ainda pergunta) ou "outra|Nome". */
	static String estado(Context c) {
		ResolveInfo ri = padrao(c);
		if (ri == null || ri.activityInfo == null) {
			return "escolher";
		}
		if (ri.activityInfo.packageName.equals(c.getPackageName())) {
			return "jogo";
		}
		// sem uma escolhida, o Android devolve a própria janela de escolha
		if (!ehCandidata(c, ri)) {
			return "escolher";
		}
		return "outra|" + ri.loadLabel(c.getPackageManager());
	}

	/**
	 * Abre a escolha da tela inicial: "ja" (já é o jogo), "papel" (a janela do
	 * Android 10+), "ajustes", "escolha" (a janela "Sempre / Só uma vez"),
	 * "app" (a página da tela inicial da TV: "Limpar padrões"), "config" ou ""
	 * (nada abriu). sozinho (o jogo pedindo na tela de espera): só as janelas
	 * de escolha, nunca a página do app nem os ajustes gerais.
	 */
	static String escolher(Activity a, boolean sozinho) {
		String agora = estado(a);
		if (agora.equals("jogo")) {
			return "ja";
		}
		pedidoSozinho = sozinho;
		if (Build.VERSION.SDK_INT >= 29 && pedirPapel(a)) {
			return "papel";
		}
		return semPapel(a, agora, sozinho);
	}

	private static boolean pedirPapel(Activity a) {
		try {
			RoleManager rm = a.getSystemService(RoleManager.class);
			if (rm == null || !rm.isRoleAvailable(RoleManager.ROLE_HOME) || rm.isRoleHeld(RoleManager.ROLE_HOME)) {
				return false;
			}
			pedidoEm = SystemClock.elapsedRealtime();
			a.startActivityForResult(rm.createRequestRoleIntent(RoleManager.ROLE_HOME), PEDIDO_PAPEL);
			return true;
		} catch (Throwable t) {
			Log.i(TAG, "inicio: papel: " + t);
			return false;
		}
	}

	/** A janela do papel voltou: se ela nem apareceu (TV sem essa janela), segue pelos ajustes. */
	static void depoisDoPapel(Activity a, int resultado) {
		if (resultado == Activity.RESULT_OK || SystemClock.elapsedRealtime() - pedidoEm > 1500) {
			return;
		}
		String agora = estado(a);
		if (!agora.equals("jogo")) {
			semPapel(a, agora, pedidoSozinho);
		}
	}

	private static String semPapel(Activity a, String agora, boolean sozinho) {
		if (abrir(a, new Intent(Settings.ACTION_HOME_SETTINGS))) {
			return "ajustes";
		}
		if (agora.equals("escolher") && abrir(a, home())) {
			return "escolha";
		}
		if (sozinho) {
			return "";
		}
		ResolveInfo ri = padrao(a);
		if (ri != null && ri.activityInfo != null && !ri.activityInfo.packageName.equals(a.getPackageName())
				&& abrir(a, new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + ri.activityInfo.packageName)))) {
			return "app";
		}
		if (abrir(a, new Intent(Settings.ACTION_SETTINGS))) {
			return "config";
		}
		return "";
	}

	// ------------------------------------------------------------ saída
	/** A tela inicial da própria TV (a de maior prioridade que não é o jogo), ou null. */
	private static ResolveInfo outraTela(Context c) {
		PackageManager pm = c.getPackageManager();
		ResolveInfo melhor = null;
		for (ResolveInfo r : pm.queryIntentActivities(home(), PackageManager.MATCH_DEFAULT_ONLY)) {
			if (r.activityInfo == null || r.activityInfo.packageName.equals(c.getPackageName())) {
				continue;
			}
			// a "FallbackHome" dos Ajustes (só a do começo do boot) tem prioridade -1000
			if (melhor == null || r.priority > melhor.priority
					|| (r.priority == melhor.priority && sistema(r) && !sistema(melhor))) {
				melhor = r;
			}
		}
		return melhor;
	}

	private static boolean sistema(ResolveInfo r) {
		return (r.activityInfo.applicationInfo.flags & ApplicationInfo.FLAG_SYSTEM) != 0;
	}

	// ------------------------------------------------------------ o operador saiu
	private static final long SAIDA_MS = 15 * 60 * 1000L;

	/** O operador saiu para a tela da TV: o jogo não volta sozinho por 15 min (nem depois, até religar ou abrir o jogo). */
	static void marcarSaida(Context c) {
		try {
			java.io.File f = new java.io.File(c.getFilesDir(), "saida_tv");
			java.io.FileOutputStream o = new java.io.FileOutputStream(f);
			o.write((SystemClock.elapsedRealtime() + SAIDA_MS + "").getBytes("US-ASCII"));
			o.close();
		} catch (Throwable ignored) {
		}
	}

	/** O jogo abriu: a saída do operador acabou. */
	static void limparSaida(Context c) {
		try {
			new java.io.File(c.getFilesDir(), "saida_tv").delete();
		} catch (Throwable ignored) {
		}
	}

	static boolean operadorSaiu(Context c) {
		try {
			java.io.File f = new java.io.File(c.getFilesDir(), "saida_tv");
			if (!f.exists()) {
				return false;
			}
			byte[] b = new byte[24];
			java.io.FileInputStream i = new java.io.FileInputStream(f);
			int n = i.read(b);
			i.close();
			long ate = Long.parseLong(new String(b, 0, Math.max(n, 0), "US-ASCII").trim());
			long agora = SystemClock.elapsedRealtime();
			// (religou a TV: o relógio recomeçou - a saída não vale mais)
			return agora < ate && ate - agora <= SAIDA_MS;
		} catch (Throwable t) {
			return false;
		}
	}

	/**
	 * O jogo pode se trazer para a frente sozinho? Não com o operador usando a
	 * TV (saída) nem com a TV devolvida (o abrir ao ligar desligado no menu).
	 */
	static boolean podeTrazerJogo(Context c) {
		return !operadorSaiu(c) && telaDoJogoLigada(c);
	}

	/** A tela inicial da própria TV, sem marcar nada (o HOME durante a saída). */
	static boolean abrirTelaDaTv(Context c) {
		ResolveInfo outra = outraTela(c);
		if (outra != null) {
			Intent i = home().setClassName(outra.activityInfo.packageName, outra.activityInfo.name)
					.addFlags(Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
			if (abrir(c, i)) {
				return true;
			}
		}
		return abrir(c, new Intent(Settings.ACTION_SETTINGS));
	}

	// ------------------------------------------------------------ pelo adb da própria TV
	private static final int PORTA_ADB = 5555;
	private static final String DESLIGADAS = "/data/local/tmp/strikekids_telas_desligadas.txt";
	private static final String[] TELAS_DO_GOOGLE = {"com.google.android.apps.tv.launcherx",
			"com.google.android.tungsten.setupwraith", "com.google.android.tvlauncher"};

	/**
	 * O JOGO SE PREPARA SOZINHO: com a Depuração USB ligada (Opções do
	 * desenvolvedor), entra no adb da própria TV (AdbDaTv) e faz o mesmo do
	 * PREPARAR_TV.bat - a tela inicial do jogo ligada e escolhida, as telas da
	 * TV desligadas (só depois de conferir a do jogo), "Sobrepor" permitido e
	 * TV sempre ligada. A TV pergunta "Permitir depuração?" uma vez (no
	 * máximo uma vez a cada vez que a TV liga); com "Sempre permitir", nunca
	 * mais. Devolve: "pronta", "incompleta", "adb_desligado" (nada aparece),
	 * "sem_permissao", "devolvida" (o -DevolverTv desligou a tela do jogo)
	 * ou "erro: ...". Demorado: nunca na linha da tela.
	 */
	static String prepararPeloAdb(Context c) {
		String r = prepararPeloAdbSemGuardar(c);
		c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("adb", r.startsWith("erro") ? "erro" : r).commit();
		return r;
	}

	private static String prepararPeloAdbSemGuardar(Context c) {
		if (!telaDoJogoLigada(c)) {
			return "devolvida";
		}
		AdbDaTv adb;
		try {
			adb = AdbDaTv.conectar("127.0.0.1", PORTA_ADB, 1500);
		} catch (IOException e) {
			return "adb_desligado";
		}
		try {
			SharedPreferences p = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
			long ligou = ligouEm(c);
			boolean podePerguntar = p.getLong("adb_perguntou", Long.MIN_VALUE) != ligou;
			if (podePerguntar) {
				p.edit().putLong("adb_perguntou", ligou).commit();
			}
			if (!adb.entrar(chaveDoJogo(c), "StrikeKids@tv", podePerguntar, 5000, 120000)) {
				return "sem_permissao";
			}
			String saida = adb.shell(comandoPreparar(c), 60000);
			Log.i(TAG, "inicio: pelo adb: " + saida.trim().replace('\n', ' '));
			return saida.contains("TV_PRONTA") ? "pronta" : "incompleta";
		} catch (Throwable t) {
			Log.i(TAG, "inicio: pelo adb: " + t);
			return "erro: " + t;
		} finally {
			adb.close();
		}
	}

	/** Um número que muda a cada vez que a TV liga (para perguntar no máximo uma vez). */
	private static long ligouEm(Context c) {
		try {
			int vezes = Settings.Global.getInt(c.getContentResolver(), "boot_count", -1);
			if (vezes >= 0) {
				return vezes;
			}
		} catch (Throwable ignored) {
		}
		return (System.currentTimeMillis() - SystemClock.elapsedRealtime()) / 600000L;
	}

	/** A chave do jogo para o adb da TV: criada uma vez e guardada no jogo. */
	private static KeyPair chaveDoJogo(Context c) throws Exception {
		File priv = new File(c.getFilesDir(), "adb_chave.pk8");
		File pub = new File(c.getFilesDir(), "adb_chave.pub");
		KeyFactory kf = KeyFactory.getInstance("RSA");
		if (priv.exists() && pub.exists()) {
			try {
				return new KeyPair(kf.generatePublic(new X509EncodedKeySpec(lerTudo(pub))),
						kf.generatePrivate(new PKCS8EncodedKeySpec(lerTudo(priv))));
			} catch (Throwable estragada) {
				Log.i(TAG, "inicio: chave do adb estragada: nova");
			}
		}
		KeyPairGenerator g = KeyPairGenerator.getInstance("RSA");
		g.initialize(2048);
		KeyPair k = g.generateKeyPair();
		gravarTudo(priv, k.getPrivate().getEncoded());
		gravarTudo(pub, k.getPublic().getEncoded());
		return k;
	}

	private static byte[] lerTudo(File f) throws IOException {
		RandomAccessFile r = new RandomAccessFile(f, "r");
		try {
			byte[] b = new byte[(int) r.length()];
			r.readFully(b);
			return b;
		} finally {
			r.close();
		}
	}

	private static void gravarTudo(File f, byte[] b) throws IOException {
		FileOutputStream o = new FileOutputStream(f);
		try {
			o.write(b);
		} finally {
			o.close();
		}
	}

	/**
	 * As telas iniciais da TV que saem: as que o Android mostra (menos o jogo,
	 * os Ajustes e as de fundo, com prioridade negativa) e as do Google TV.
	 */
	static List<String> outrasTelasIniciais(Context c) {
		List<String> lista = new ArrayList<String>();
		for (ResolveInfo r : c.getPackageManager().queryIntentActivities(home(), PackageManager.MATCH_DEFAULT_ONLY)) {
			if (r.activityInfo == null || r.priority < 0) {
				continue;
			}
			String p = r.activityInfo.packageName;
			if (p.equals(c.getPackageName()) || p.equals("android") || p.matches("com\\.android\\.(tv\\.)?settings") || lista.contains(p)) {
				continue;
			}
			lista.add(p);
		}
		for (String g : TELAS_DO_GOOGLE) {
			if (!lista.contains(g)) {
				lista.add(g);
			}
		}
		return lista;
	}

	/** Os comandos do PREPARAR_TV.bat para esta TV (AdbDaTv.comandoPreparar). */
	static String comandoPreparar(Context c) {
		return AdbDaTv.comandoPreparar(c.getPackageName(), StrikeInicioAtivo.class.getName(), outrasTelasIniciais(c), DESLIGADAS);
	}

	// ------------------------------------------------------------ o guarda espera
	/**
	 * O GUARDA (StrikeSempre) traz o jogo de volta quando ele sai da tela; aqui
	 * ele espera um pouco: o jogo pedindo uma permissão ou abrindo uma tela do
	 * Android (instalação, janela do USB, tela inicial, acessibilidade).
	 */
	static void pausarGuarda(Context c, long ms) {
		c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
				.putLong("guarda_ate", SystemClock.elapsedRealtime() + ms).commit();
	}

	static boolean guardaPausada(Context c) {
		long ate = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getLong("guarda_ate", 0);
		long agora = SystemClock.elapsedRealtime();
		// (depois de a TV religar o relógio recomeça: um "até" maior que 20 min é velho)
		return agora < ate && ate - agora <= 20 * 60000L;
	}

	// ------------------------------------------------------------ devolver a TV
	/**
	 * A tela inicial do jogo (StrikeInicioAtivo) está ligada? DEVOLVER A TV
	 * (menu do operador) a desliga: aí nada abre o jogo sozinho.
	 */
	static boolean telaDoJogoLigada(Context c) {
		try {
			int e = c.getPackageManager().getComponentEnabledSetting(new ComponentName(c, StrikeInicioAtivo.class));
			return e != PackageManager.COMPONENT_ENABLED_STATE_DISABLED
					&& e != PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER;
		} catch (Throwable t) {
			return true;
		}
	}

	/**
	 * DEVOLVER A TV (menu do operador): o jogo PARA de abrir sozinho - deixa
	 * de ser a tela inicial (a da TV volta), o serviço de abrir ao ligar se
	 * desliga e o aviso de "ligou" não abre mais nada. O jogo continua
	 * instalado e abre pela lista de apps. Volta tudo pela instalação (menu
	 * do operador).
	 */
	static String devolverTv(Context c) {
		try {
			c.getPackageManager().setComponentEnabledSetting(new ComponentName(c, StrikeInicioAtivo.class),
					PackageManager.COMPONENT_ENABLED_STATE_DISABLED, PackageManager.DONT_KILL_APP);
		} catch (Throwable t) {
			Log.i(TAG, "devolver: tela inicial: " + t);
		}
		try {
			c.getPackageManager().clearPackagePreferredActivities(c.getPackageName());
		} catch (Throwable t) {
			Log.i(TAG, "devolver: padrão: " + t);
		}
		StrikeAutoOk.desligar();
		try {
			c.stopService(new Intent(c, StrikeSempre.class));
		} catch (Throwable t) {
			Log.i(TAG, "devolver: guarda: " + t);
		}
		limparSaida(c);
		return abrirTelaDaTv(c) ? "ok" : "";
	}

	/** O abrir ao ligar volta (a instalação pede a tela inicial de novo). */
	static void religar(Context c) {
		try {
			c.getPackageManager().setComponentEnabledSetting(new ComponentName(c, StrikeInicioAtivo.class),
					PackageManager.COMPONENT_ENABLED_STATE_ENABLED, PackageManager.DONT_KILL_APP);
		} catch (Throwable t) {
			Log.i(TAG, "religar: " + t);
		}
	}

	/** Abre a tela inicial da própria TV (ou os ajustes): o nome dela, "config" ou "". */
	static String sairParaTv(Context c) {
		marcarSaida(c);
		ResolveInfo outra = outraTela(c);
		if (outra != null) {
			Intent i = home().setClassName(outra.activityInfo.packageName, outra.activityInfo.name)
					.addFlags(Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
			if (abrir(c, i)) {
				return outra.loadLabel(c.getPackageManager()).toString();
			}
		}
		return abrir(c, new Intent(Settings.ACTION_SETTINGS)) ? "config" : "";
	}

	/**
	 * HOME 5 vezes em 10 s (ou o jogo caindo sem parar): true = sair para a tela da TV.
	 *
	 * A conta é só DESTA vez que a TV ligou. O relógio usado (elapsedRealtime)
	 * recomeça do zero a cada vez que a TV liga, e a TV abre a tela inicial
	 * sempre mais ou menos no mesmo segundo: sem separar por ligada, a
	 * abertura de cada dia somava com a do dia anterior e, na 5ª vez que a TV
	 * ligava, o jogo "saía para a tela da TV" sozinho em vez de abrir.
	 */
	static boolean pediuParaSair(Context c) {
		SharedPreferences p = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
		long agora = SystemClock.elapsedRealtime();
		long ligada = ligada(c);
		long desde = p.getLong("desde", 0);
		int vezes = p.getInt("vezes", 0);
		if (ligada != p.getLong("ligada", Long.MIN_VALUE) || agora < desde || agora - desde > JANELA_SAIR_MS) {
			desde = agora;
			vezes = 0;
		}
		// no começo (o próprio Android abrindo a tela inicial, o lançador da
		// TV montando, o Arduino e a câmera aparecendo no USB) não conta
		if (agora < SEM_CONTAR_AO_LIGAR_MS) {
			vezes = 0;
		} else {
			vezes++;
		}
		boolean sair = vezes >= VEZES_PARA_SAIR;
		p.edit().putLong("ligada", ligada).putLong("desde", sair ? 0 : desde).putInt("vezes", sair ? 0 : vezes).commit();
		return sair;
	}

	/**
	 * Um número que muda a cada vez que a TV liga: o contador de ligadas do
	 * Android (7+, boot_count) ou, sem ele, o minuto em que ela ligou
	 * (negativo, para não se confundir com o contador).
	 */
	private static long ligada(Context c) {
		try {
			int n = Settings.Global.getInt(c.getContentResolver(), "boot_count", -1);
			if (n >= 0) {
				return n;
			}
		} catch (Throwable ignored) {
		}
		long minuto = (System.currentTimeMillis() - SystemClock.elapsedRealtime()) / 60000L;
		return -1 - Math.abs(minuto);
	}

	// ------------------------------------------------------------ volta da espera
	/**
	 * Tela apagada 10 s ou mais e acesa de novo = o jogo reinicia do zero.
	 * Fica ouvindo enquanto o processo do jogo viver (mesmo com o jogo
	 * fechado ou atrás de outro app).
	 */
	static void ouvirTela(Activity atividade) {
		if (tela != null) {
			return;
		}
		final Context app = atividade.getApplicationContext();
		tela = new BroadcastReceiver() {
			@Override
			public void onReceive(Context c, Intent i) {
				if (Intent.ACTION_SCREEN_OFF.equals(i.getAction())) {
					apagouEm = SystemClock.elapsedRealtime();
					return;
				}
				long apagada = apagouEm > 0 ? SystemClock.elapsedRealtime() - apagouEm : 0;
				apagouEm = 0;
				if (apagada < APAGADA_PARA_REINICIAR_MS || !podeTrazerJogo(app)) {
					return;   // (o operador está usando a TV, ou a TV foi devolvida)
				}
				Log.i(TAG, "inicio: a TV voltou da espera (" + apagada / 1000 + " s): o jogo reinicia");
				new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
					@Override
					public void run() {
						try {
							ProcessPhoenix.triggerRebirth(app);
						} catch (Throwable t) {
							Log.i(TAG, "inicio: reiniciar: " + t);
						}
					}
				}, ESPERA_AO_ACENDER_MS);
			}
		};
		IntentFilter f = new IntentFilter(Intent.ACTION_SCREEN_OFF);
		f.addAction(Intent.ACTION_SCREEN_ON);
		try {
			app.registerReceiver(tela, f);
		} catch (Throwable t) {
			tela = null;
			Log.i(TAG, "inicio: tela: " + t);
		}
	}
}
