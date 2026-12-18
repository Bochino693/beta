extends Node

## INSTALAÇÃO DA TV BOX - UMA VEZ SÓ, COM ALGUÉM APERTANDO OK.
##
## Na primeira vez que o jogo abre na TV Box aparece o convite "PRIMEIRA
## INSTALAÇÃO: aperte OK no controle remoto". Com o OK, uma janela do Android
## por vez, cada uma com o aviso na tela do que tocar:
##   1. CÂMERA (a foto das crianças);
##   2. NOTIFICAÇÕES (Android 13+: o aviso que abre o jogo ao ligar, na TV
##      que não deixa abrir direto);
##   3. ARDUINO no USB: "Sempre abrir" / "Usar por padrão" - o Android dá a
##      permissão sozinho a cada boot e ainda abre o jogo;
##   4. SOBREPOR A OUTROS APPS (Android 10+, se a TV tiver a página): o jogo
##      abre ao ligar mesmo sem ser a tela inicial;
##   5. TELA INICIAL: STRIKE KIDS + SEMPRE - a TV liga direto no jogo, sem
##      nem carregar o lançador dela;
##   6. ABRIR AO LIGAR E ARDUINO (acessibilidade): o serviço "Strike Kids:
##      abrir ao ligar e Arduino" abre o jogo a cada vez que a TV liga (as
##      TVs com Android de TV não aceitam outro app como tela inicial e
##      bloqueiam o abrir ao ligar comum), traz o jogo de volta quando o
##      lançador da TV aparece e aperta OK na janela do USB (sem "Sempre").
## O que já está permitido é pulado. O CONVITE APARECE UMA VEZ SÓ (por
## versão da instalação): fica guardado assim que aparece, feito ou não - o
## cliente nunca vê o convite de novo. Para rodar de novo: menu do operador,
## "> INSTALAÇÃO".
## Ninguém apertou OK (a TV Box já está no cliente, sem controle): o convite
## some e nenhuma janela do Android abre - o jogo segue normal.
##
## (9.x) ABRIR AO LIGAR, SEMPRE - como o Dragon Bowling: há TV Box que não
## avisa "ligou" a nenhum app (nem ao jogo, nem aos apps de auto start). A
## instalação volta a pedir os dois caminhos que o Android nunca bloqueia:
## a TELA INICIAL (STRIKE KIDS + SEMPRE) e o serviço "Strike Kids: abrir ao
## ligar e Arduino" (acessibilidade). Os dois esperam o OK do controle antes
## de abrir a tela do Android, para dar tempo de ler o que fazer nela, e vêm
## ANTES do Arduino: com o serviço ligado, ele mesmo aperta o OK da janela
## do USB.

signal acabou

## (8.7) sem o passo da acessibilidade: na TV Box a janela do Arduino tem
## "USAR POR PADRÃO" (fica salvo) e quem abre o jogo é a TELA INICIAL
## (8.8) sem a TELA INICIAL: o jogo não é mais "app padrão" (a TV Box nunca
## pergunta); quem abre o jogo ao ligar é o aviso de "ligou" do Android
const PASSOS := ["camera", "notificacoes", "sobrepor", "inicio", "auto_ok", "arduino"]
## a instalação mudou: a TV que já tinha feito convida de novo UMA vez (o que
## já está feito é pulado). 3: a tela inicial e o serviço de abrir ao ligar
## voltaram (antes do Arduino)
const VERSAO := 4
## (4) os passos COM_OK não ficam mais esperando só o OK do controle remoto:
## abrem sozinhos depois deste tempo de leitura (antes, sem o OK em 90 s,
## eram pulados em silêncio - a TV ficava sem a tela inicial e sem o serviço)
const ESPERA_LER_S := 8.0
## os passos que esperam o OK do controle antes de abrir a tela do Android
const COM_OK := ["inicio", "auto_ok"]
const CONVITE_S := 120.0
const ESPERA_ARDUINO_S := 25.0
const JANELA_MAX_S := 90.0
const NOTIFICACOES := "android.permission.POST_NOTIFICATIONS"
const DICAS := {
	"camera": "1/4  CÂMERA: na janela do Android toque em PERMITIR\n(a foto das crianças no placar)",
	"notificacoes": "2/4  NOTIFICAÇÕES: toque em PERMITIR\n(o aviso que abre o jogo quando a TV liga)",
	"arduino": "3/4  ARDUINO: marque \"USAR POR PADRÃO\" (SEMPRE) e toque em OK\nfica salvo: o Arduino nunca mais pergunta, nem depois de desligar",
	"arduino_conectar": "3/4  ARDUINO: conecte o cabo USB do Arduino na TV Box agora\n(na janela que aparecer marque \"USAR POR PADRÃO\" e OK)",
	"sobrepor": "4/4  Ligue \"PERMITIR SOBREPOR A OUTROS APPS\" para o STRIKE KIDS\ne aperte VOLTAR: assim o jogo abre sozinho toda vez que a TV Box liga",
	"inicio": "5/5  TELA INICIAL (a TV Box liga direto no jogo)\nna janela escolha STRIKE KIDS e toque em SEMPRE.\nAbriu a página de outro app? toque em LIMPAR PADRÕES, aperte HOME\ne escolha STRIKE KIDS > SEMPRE",
	"auto_ok": "6/6  ABRIR AO LIGAR E ARDUINO DIRETO (uma vez só)\nna tela que abrir, LIGUE \"STRIKE KIDS: ABRIR AO LIGAR E ARDUINO\",\nconfirme e aperte VOLTAR (\"configuração restrita\"? Ajustes > Apps > Strike Kids > permitir)",
}

var hud: Node
var forcado := false            # o operador pediu (menu): sem o convite
var _plugin: Object
var _fase := "convite"          # convite | dica | janela | pausa | fim
var _passo := -1
var _t := 0.0
var _saiu_da_frente := false
var _ok_passo := false        # passo 6: espera o OK do controle (para dar tempo de ler)


func _ready() -> void:
	pause_mode = Node.PAUSE_MODE_PROCESS
	if Engine.has_singleton("StrikeSerial"):
		_plugin = Engine.get_singleton("StrikeSerial")
	# UMA VEZ SÓ: guardado já (o convite não volta a cada vez que o jogo abre)
	marcar_feita()
	if forcado:
		_proximo()
	elif _so_falta_auto_ok():
		# a TV perguntou do Arduino de novo: o motivo e o que fazer, claro
		_aviso("A TV PERGUNTA DO ARDUINO TODA VEZ QUE LIGA?\nAPERTE OK NO CONTROLE e ligue \"STRIKE KIDS: ABRIR AO LIGAR E ARDUINO\"\n(uma vez só: a TV nunca mais pergunta e liga direto no jogo)")
	else:
		_aviso("PRIMEIRA INSTALAÇÃO DO STRIKE KIDS\naperte OK no controle remoto para liberar a câmera, o Arduino\ne o jogo abrindo sozinho ao ligar a TV (uma vez só)")


## Falta a instalação nesta TV Box? (só no Android, só a primeira vez)
static func falta() -> bool:
	if OS.get_name() != "Android":
		return false
	return int(Ajustes.valor("android", "instalacao_versao")) < VERSAO


## Só falta o serviço (o resto já foi permitido)? (8.7: o serviço não faz
## mais parte da instalação)
func _so_falta_auto_ok() -> bool:
	return false


## Já está tudo permitido (instalado pelo PC, com o adb - GERAR_APK -TelaInicial)?
## Então a instalação nem convida: fica feita, em silêncio.
static func nada_falta() -> bool:
	var plugin: Object = Engine.get_singleton("StrikeSerial") if Engine.has_singleton("StrikeSerial") else null
	for p in PASSOS:
		if _precisa_com(p, plugin):
			return false
	return true


func _aviso(texto: String) -> void:
	if hud != null:
		hud.aviso_android(texto)


func _input(event: InputEvent) -> void:
	if not event.is_pressed() or event.is_echo():
		return
	if _fase == "dica" and _passo >= 0 and PASSOS[_passo] in COM_OK:
		# OK do controle remoto, ou START / BOLINHA (centro) da máquina
		var ok := event is InputEventKey and (event as InputEventKey).scancode in [KEY_ENTER, KEY_KP_ENTER, KEY_SPACE]
		if not ok:
			ok = ArcadeControls.eh_start(event) or ArcadeControls.tecla_jogada(event) == "C"
		if ok:
			get_tree().set_input_as_handled()
			_ok_passo = true
		return
	if _fase != "convite":
		return
	# só o controle remoto ou um teclado (quem pode responder às janelas
	# do Android) - a bola e o START da máquina seguem para o jogo
	if event is InputEventKey and (event as InputEventKey).scancode in [KEY_ENTER, KEY_KP_ENTER, KEY_SPACE]:
		get_tree().set_input_as_handled()
		Sons.tocar("selecao")
		_proximo()


func _notification(what: int) -> void:
	if what == NOTIFICATION_WM_FOCUS_OUT or what == NOTIFICATION_APP_PAUSED:
		_saiu_da_frente = true
	elif (what == NOTIFICATION_WM_FOCUS_IN or what == NOTIFICATION_APP_RESUMED) and _fase == "janela" and _saiu_da_frente:
		# a janela do Android fechou: o próximo passo, depois de um respiro
		_fase = "pausa"
		_t = 0.0


func _process(delta: float) -> void:
	_t += delta / max(Engine.time_scale, 0.01)
	match _fase:
		"convite":
			if _t > CONVITE_S:
				# ninguém aqui: nada de janela do Android (tenta na próxima vez)
				_acabar(false)
		"dica":
			if PASSOS[_passo] == "arduino" and not ArduinoBridge.sem_permissao():
				if ArduinoBridge.connected or _t > ESPERA_ARDUINO_S:
					_proximo()   # conectou (ou ninguém conectou): segue
				return
			if PASSOS[_passo] in COM_OK:
				# o texto fica ESPERA_LER_S (para ler o que fazer na tela do
				# Android) e a tela abre sozinha; o OK / START abre antes
				if _ok_passo or _t > ESPERA_LER_S:
					_abrir_janela()
				return
			if _t > 1.4:
				_abrir_janela()
		"janela":
			# (a janela do Arduino e a da câmera têm o próprio aviso)
			if _t > JANELA_MAX_S or (_t > 4.0 and not _saiu_da_frente):
				_proximo()
		"pausa":
			if _t > 1.0:
				_proximo()


func _proximo() -> void:
	while true:
		_passo += 1
		if _passo >= PASSOS.size():
			_aviso("PRONTO! A TV BOX ESTÁ INSTALADA\no jogo abre sozinho ao ligar e não pergunta mais nada")
			_fase = "fim"
			get_tree().create_timer(4.0, true).connect("timeout", self, "_acabar", [true])
			return
		if _precisa(PASSOS[_passo]):
			break
	_fase = "dica"
	_t = 0.0
	_saiu_da_frente = false
	var p: String = PASSOS[_passo]
	var dica: String = DICAS["arduino_conectar"] if p == "arduino" and not ArduinoBridge.sem_permissao() else DICAS[p]
	_ok_passo = false
	if p in COM_OK:
		dica += "\n(abre sozinho em %d s - ou aperte OK / START)" % int(ESPERA_LER_S)
	_aviso(_numerada(dica))


## O número do passo sai da ordem da lista (a ordem mudou nesta versão): o
## "3/4  " antigo do começo da dica é trocado pelo de agora.
func _numerada(dica: String) -> String:
	var i := dica.find("  ")
	if i > 0 and i <= 5 and dica.substr(0, i).find("/") > 0:
		dica = dica.substr(i + 2)
	return "%d/%d  %s" % [_passo + 1, PASSOS.size(), dica]


func _precisa(p: String) -> bool:
	return _precisa_com(p, _plugin)


static func _precisa_com(p: String, plugin: Object) -> bool:
	match p:
		"camera":
			return bool(Ajustes.valor("jogo", "foto")) and not OS.get_granted_permissions().has(Fotos.PERMISSAO)
		"notificacoes":
			var api := int(plugin.call("api")) if plugin != null and plugin.has_method("api") else 0
			return api >= 33 and not OS.get_granted_permissions().has(NOTIFICACOES)
		"arduino":
			return ArduinoBridge.tem_plugin() and not ArduinoBridge.connected
		"sobrepor":
			return plugin != null and "sobrepor" in str(plugin.call("falta_ao_ligar"))
		"inicio":
			return plugin != null and "inicio" in str(plugin.call("falta_ao_ligar"))
		"auto_ok":
			return plugin != null and plugin.has_method("auto_ok_ligado") and not bool(plugin.call("auto_ok_ligado"))
	return false


func _abrir_janela() -> void:
	_fase = "janela"
	_t = 0.0
	# uma janela do Android vai abrir: o guarda (StrikeSempre) não traz o jogo por cima dela
	if _plugin != null and _plugin.has_method("pausar_guarda"):
		_plugin.call("pausar_guarda", 180000)
	match PASSOS[_passo]:
		"camera":
			Fotos.pedir_permissao_agora()
		"notificacoes":
			OS.request_permission(NOTIFICACOES)
		"arduino":
			ArduinoBridge.pedir_permissao_agora()
		"sobrepor":
			if str(_plugin.call("pedir_sobrepor")) == "":
				_proximo()   # a TV não tem essa página
		"inicio":
			var r := str(_plugin.call("escolher_tela_inicial"))
			if r == "" or r == "ja":
				_proximo()
		"auto_ok":
			if str(_plugin.call("pedir_auto_ok")) == "":
				_proximo()   # a TV não tem a página


## Guarda que a instalação desta versão está feita (sem convidar de novo).
static func marcar_feita() -> void:
	Ajustes.definir("android", "instalacao_feita", true)
	Ajustes.definir("android", "instalacao_versao", VERSAO)


func _acabar(feita: bool) -> void:
	if feita:
		marcar_feita()
	_aviso("")
	_fase = "fim"
	emit_signal("acabou")
	queue_free()
