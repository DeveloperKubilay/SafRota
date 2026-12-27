package com.safrota.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.VibrationEffect
import android.os.Vibrator
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

@kotlinx.serialization.Serializable
private data class Kept(val route: Route, val leg: Int = 0, val riding: Boolean = false, val speaker: Boolean = false)

data class ActiveJourney(val route: Route, val state: JourneyState, val undo: Boolean = false)

internal fun isHeadphonesConnected(audio: AudioManager) = audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any {
    it.type in setOf(AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, 23 /* işitme cihazı */, 26 /* BLE kulaklık */)
}

/** Ekran kapalıyken de "inme zamanı" uyarısını veren ön plan servisi. */
class JourneyService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var journey: Journey? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var unsaid: String? = null // ses motoru açılırken gelen uyarı
    private var signal = true
    private val locator by lazy { Locator(this) }
    private val keep by lazy { java.io.File(filesDir, "yolculuk.json") }
    private var wake: PowerManager.WakeLock? = null
    private var ending = false
    private var destroyed = false
    private var uttSeq = 0L
    @Volatile private var focus: AudioFocusRequest? = null
    private val focusLock = Any()
    private val manager by lazy { getSystemService(NOTIFICATION_SERVICE) as NotificationManager }
    private val audio by lazy { getSystemService(AUDIO_SERVICE) as AudioManager }

    override fun onBind(i: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == STOP) { finish(clearAlert = true); return START_NOT_STICKY }
        manager.createNotificationChannel(NotificationChannel(ONGOING, "Yolculuk takibi", NotificationManager.IMPORTANCE_LOW))
        manager.createNotificationChannel(NotificationChannel(ALERTS, "İnme uyarıları", NotificationManager.IMPORTANCE_HIGH).apply {
            enableVibration(true)
            vibrationPattern = BUZZ
        })
        // Telefon servisi kapattıysa Android onu boş istekle yeniden açar; yolculuk diskten sürer.
        val fresh = pending
        val saved = if (fresh == null) runCatching { AppJson.decodeFromString(Kept.serializer(), keep.readText()) }.getOrNull() else null
        val route = fresh ?: saved?.route?.takeIf(::current)
        val aboard = if (fresh != null) pendingAboard else false
        pending = null
        if (route == null) {
            runCatching {
                val n = Notification.Builder(this, ONGOING).setSmallIcon(R.drawable.ic_directions).setContentTitle("SafRota").build()
                if (Build.VERSION.SDK_INT >= 29 && locator.allowed()) startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
                else startForeground(1, n)
            }
            finish()
            return START_NOT_STICKY
        }
        destroyed = false
        val j = Journey(route, System.currentTimeMillis(), aboard)
        if (saved != null) {
            j.resume(saved.leg, saved.riding)
            speakerFlow.value = saved.speaker
        } else {
            speakerFlow.value = false
        }
        journey = j
        try {
            if (Build.VERSION.SDK_INT >= 29) startForeground(1, ongoing(route, j.state), ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
            else startForeground(1, ongoing(route, j.state))
        } catch (e: Exception) {
            // İzin geri alınmış ya da Android arka planda konumlu servise izin vermemiş olabilir.
            // Kayıt silinmez: kişi uygulamayı açınca takip kaldığı yerden sürer.
            manager.notify(2, Notification.Builder(this, ALERTS).setSmallIcon(R.drawable.ic_notifications).setContentTitle("Yolculuk takibi durdu")
                .setContentText("Sürmesi için dokunup SafRota'yı aç.").setAutoCancel(true).setContentIntent(open()).build())
            journey = null
            active.value = null
            speakerFlow.value = false
            saveSpeaker = null
            stopSelf()
            return START_NOT_STICKY
        }
        scope.coroutineContext[kotlinx.coroutines.Job]?.children?.forEach { it.cancel() }
        if (tts == null) tts = TextToSpeech(this) { ok ->
            if (destroyed) return@TextToSpeech
            ttsReady = ok == TextToSpeech.SUCCESS && (tts?.setLanguage(TR) ?: -1) >= 0
            unsaid?.let { speak(it) }
            unsaid = null
        }
        if (saved != null) manager.cancel(2) // "takip durdu" uyarısı artık geçersiz
        ending = false
        // Tünelde konum gelmezken işlemci uyursa tahmin durur; yolculuk süresiyle sınırlı uyanık tut.
        wake?.takeIf { it.isHeld }?.release()
        val left = (epoch(route.end) ?: 0) - System.currentTimeMillis() + 3_600_000L
        wake = (getSystemService(POWER_SERVICE) as PowerManager).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "safrota:yolculuk").apply { acquire(left.coerceIn(600_000L, 6 * 3_600_000L)) }
        kept = null
        remember(route, j.state)
        saveSpeaker = { remember(route, j.state) }
        step = { handle(route, j.next(System.currentTimeMillis())) }
        back = { j.undo(System.currentTimeMillis()); handle(route, emptyList()) }
        active.value = ActiveJourney(route, j.state)
        scope.launch { locator.updates(4_000).collect { handle(route, j.onLocation(it.latitude, it.longitude, it.accuracy, System.currentTimeMillis(), if (it.hasSpeed()) it.speed else -1f)) } }
        scope.launch { while (true) { delay(10_000); checkSignal(route); handle(route, j.onTick(System.currentTimeMillis())) } }
        scope.launch { watchVehicle(route, j) }
        scope.launch { learnAlternatives(route, j) }
        return START_STICKY
    }

    /** Konum kapatılınca susup beklemek yerine söyler; açılınca takip sürer. */
    private fun checkSignal(route: Route) {
        val ok = locator.enabled()
        if (ok == signal) return
        signal = ok
        if (!ok) handle(route, listOf(Alert("Konum servisi kapalı", "Durak takibi için konumu aç. Şu an sefer saatine göre tahmin ediliyor.", true)))
        else manager.cancel(2)
    }

    /** Yerine binilebilecek hatların yolu; hangisine binildiği bununla anlaşılır. */
    private suspend fun learnAlternatives(route: Route, j: Journey) {
        val api = api(this)
        route.legs.forEachIndexed { i, leg ->
            if (leg.alts.isEmpty()) return@forEachIndexed
            var others = emptyList<Leg>()
            for (tries in 1..5) {
                try { others = leg.alts.mapNotNull { leg.by(api.line(it.id)) }; break } catch (e: CancellationException) { throw e } catch (e: Exception) { delay(30_000) }
            }
            j.alternatives(i, others)
        }
    }

    /** Beklenen canlı otobüslerden biri durağa yaklaşınca bir kez haber verir. Yalnız beklerken ve kalkışa az kala sorar. */
    private suspend fun watchVehicle(route: Route, j: Journey) {
        val api = api(this)
        val told = HashSet<String>()
        while (true) {
            if (j.state.done) return
            if (route.legs.drop(j.state.leg).none { it.isRide && it.mode == "bus" && it.lineId != null }) return
            val i = route.legs.indices.firstOrNull { it >= j.state.leg && route.legs[it].isRide } ?: return
            val leg = route.legs[i]
            val soon = (epoch(leg.from.time) ?: 0) - System.currentTimeMillis() < 15 * 60_000L
            if (j.state.riding || leg.mode != "bus" || leg.lineId == null || !soon) { delay(15_000); continue }
            try {
                val near = api.arrivals(leg, null).rows.filter { it.source == "live" && (it.stopsAway ?: 9) in 0..2 && "$i/${it.line}" !in told }.distinctBy { it.line }.take(3)
                if (near.isNotEmpty() && !j.state.riding && !j.state.done) {
                    near.forEach { told += "$i/${it.line}" }
                    val n = near.minOf { it.stopsAway ?: 0 }
                    val linesText = near.map { it.line }.let { list ->
                        if (list.size <= 1) list.joinToString("") else list.dropLast(1).joinToString(", ") + " ve " + list.last()
                    }
                    val stopName = stopPlain(leg.from.name)
                    handle(route, listOf(Alert("$linesText yaklaşıyor", if (n < 2) "$stopName — geliyor." else "$stopName — $n durak kaldı.", true)))
                }
            } catch (e: CancellationException) { throw e } catch (e: Exception) { /* bağlantı yoksa sonraki turda yeniden dener */ }
            delay(25_000)
        }
    }

    private var kept: Kept? = null
    private fun remember(route: Route, s: JourneyState) {
        val k = Kept(route, s.leg, s.riding, speakerFlow.value)
        if (k == kept || s.done) return
        kept = k
        runCatching { keep.writeText(AppJson.encodeToString(Kept.serializer(), k)) }
    }

    private fun handle(route: Route, alerts: List<Alert>) {
        if (destroyed) return
        val j = journey ?: return
        // Yeni araca binildi: önceki aracın "sıradaki durakta in" uyarısı ekranda kalıp yanıltmasın.
        val was = active.value?.state
        if (j.state.riding && was != null && (!was.riding || was.leg != j.state.leg)) {
            manager.cancel(2)
            // Biniş fark edildi: titretmeden, yalnız kulaklıktan söylenir.
            if (alerts.isEmpty() && !j.state.estimated) route.legs.getOrNull(j.state.leg)?.let {
                val who = if (metrobus(it.lineId)) "Metrobüse" else "${it.line} hattına"
                val leftText = if (j.state.stopsLeft <= 1) "Sıradaki durakta ineceksin: ${it.to.name}." else "${j.state.stopsLeft} durak sonra ineceksin: ${it.to.name}."
                speak("$who bindin. $leftText")
            }
        }
        active.value = ActiveJourney(route, j.state, j.canUndo(System.currentTimeMillis()))
        remember(route, j.state)
        manager.notify(1, ongoing(route, j.state))
        alerts.forEach { a ->
            manager.notify(2, Notification.Builder(this, ALERTS).setSmallIcon(R.drawable.ic_notifications).setContentTitle(a.title).setContentText(a.text)
                .setCategory(Notification.CATEGORY_ALARM).setVisibility(Notification.VISIBILITY_PUBLIC).setAutoCancel(true).setContentIntent(open()).build())
            // Bildirimlere izin yoksa kanal titremez; inme uyarısı yine de hissedilsin.
            if (!alertsVisible(this)) runCatching {
                val v = if (Build.VERSION.SDK_INT >= 31) {
                    (getSystemService(VIBRATOR_MANAGER_SERVICE) as android.os.VibratorManager).defaultVibrator
                } else {
                    @Suppress("DEPRECATION")
                    getSystemService(VIBRATOR_SERVICE) as Vibrator
                }
                v.vibrate(VibrationEffect.createWaveform(BUZZ, -1))
            }
            speak(if (a.title == "Hedefine ulaştın") {
                if (a.text == "Yolculuk tamamlandı.") "Hedefine ulaştın." else "Hedefine ulaştın, ${a.text}."
            } else "${a.title}. ${a.text}")
        }
        if (j.state.done && !ending) { ending = true; scope.launch { delay(8_000); if (j.state.done) finish(clearAlert = false) else ending = false } }
    }

    private fun ongoing(route: Route, s: JourneyState): Notification {
        val leg = route.legs.getOrNull(s.leg)
        val (title, text) = when {
            s.done || leg == null -> "Hedefine ulaştın" to ""
            leg.isRide && s.riding -> (if (s.stopsLeft == 0) "Bu durakta in" else if (s.stopsLeft == 1) "Sıradaki durakta in" else "${s.stopsLeft} durak sonra in") to "İniş: ${stopPlain(leg.to.name)}" + if (s.estimated) " (tahmini)" else ""
            leg.isRide -> "${leg.anyLine()} bekleniyor" to "${leg.from.name}, ${clock(leg.from.time)}"
            else -> "${distance(leg.meters.toDouble())} yürü" to leg.to.name.takeIf { it != "END" }.orEmpty()
        }
        val stop = PendingIntent.getService(this, 1, Intent(this, JourneyService::class.java).setAction(STOP), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, ONGOING).setSmallIcon(R.drawable.ic_directions).setContentTitle(title).setContentText(text)
            .setOngoing(true).setOnlyAlertOnce(true).setContentIntent(open())
            .addAction(Notification.Action.Builder(null, "Yolculuğu bitir", stop).build()).build()
    }

    private fun open() = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE)

    private fun abandonFocus(only: AudioFocusRequest? = null) {
        val toAbandon = synchronized(focusLock) {
            if (only != null && focus !== only) return
            focus.also { focus = null }
        }
        toAbandon?.let { audio.abandonAudioFocusRequest(it) }
    }

    /** Varsayılan olarak kulaklıkta konuşur; kişi üstten hoparlörü elle açarsa dışarıdan da söyler. */
    private fun speak(text: String) {
        if (destroyed || !Store(this).read().voice) return
        if (!isHeadphonesConnected(audio) && !speakerFlow.value) return
        if (!ttsReady) { unsaid = text; return }
        abandonFocus()
        val attrs = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
        val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK).setAudioAttributes(attrs).build()
        val uid = "sr_${++uttSeq}"
        tts?.apply {
            setAudioAttributes(attrs)
            setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(id: String?) = Unit
                override fun onDone(id: String?) { if (id == uid) abandonFocus(req) }
                override fun onStop(utteranceId: String?, interrupted: Boolean) { if (utteranceId == uid) abandonFocus(req) }
                @Deprecated("Eski Android sürümleri çağırır") override fun onError(id: String?) { if (id == uid) abandonFocus(req) }
            })
            // Telefon görüşmesi sırasında odak verilmez; araya girip konuşma, titreşim yeter.
            if (audio.requestAudioFocus(req) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) return
            synchronized(focusLock) { focus = req }
            if (speak(text, TextToSpeech.QUEUE_FLUSH, null, uid) == TextToSpeech.ERROR) abandonFocus(req)
        }
    }

    private fun finish(clearAlert: Boolean = false) {
        keep.delete()
        if (clearAlert) manager.cancel(2)
        abandonFocus()
        wake?.takeIf { it.isHeld }?.release()
        wake = null
        active.value = null
        speakerFlow.value = false
        saveSpeaker = null
        step = null
        back = null
        journey = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        destroyed = true
        abandonFocus()
        saveSpeaker = null
        step = null
        back = null
        journey = null
        scope.cancel()
        tts?.shutdown()
        wake?.takeIf { it.isHeld }?.release()
        wake = null
        active.value = null
    }

    companion object {
        private const val ONGOING = "yolculuk"
        private const val ALERTS = "uyari"
        private const val STOP = "stop"
        private val BUZZ = longArrayOf(0, 400, 150, 400, 150, 700)
        private var pending: Route? = null
        private var pendingAboard = false
        private var step: (() -> Unit)? = null
        fun next() { step?.invoke() }
        private var back: (() -> Unit)? = null
        fun undo() { back?.invoke() }
        private val active = MutableStateFlow<ActiveJourney?>(null)
        val current: StateFlow<ActiveJourney?> = active
        private val speakerFlow = MutableStateFlow(false)
        val speaker: StateFlow<Boolean> = speakerFlow
        private var saveSpeaker: (() -> Unit)? = null
        fun setSpeaker(on: Boolean) {
            speakerFlow.value = on
            saveSpeaker?.invoke()
        }

        private fun current(r: Route) = (epoch(r.end) ?: 0) + 1_800_000L > System.currentTimeMillis()

        /** Yarım kalmış yolculuk varsa uygulama açılınca sürdürür. */
        fun revive(context: Context) {
            if (active.value != null || !Locator(context).allowed()) return
            val f = java.io.File(context.filesDir, "yolculuk.json")
            if (!f.exists()) return
            val kept = runCatching { AppJson.decodeFromString(Kept.serializer(), f.readText()) }.getOrNull()
            if (kept == null || !current(kept.route)) { f.delete(); return }
            runCatching { context.startForegroundService(Intent(context, JourneyService::class.java)) }
        }

        fun start(context: Context, route: Route, aboard: Boolean = false) {
            pending = route
            pendingAboard = aboard
            context.startForegroundService(Intent(context, JourneyService::class.java))
        }
        /** İnme uyarısı telefonda görünür mü? Bildirimler veya uyarı kanalı kapalı olabilir. */
        fun alertsVisible(context: Context): Boolean {
            val m = context.getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            return m.areNotificationsEnabled() && m.getNotificationChannel(ALERTS)?.importance != NotificationManager.IMPORTANCE_NONE
        }
        fun stop(context: Context) {
            speakerFlow.value = false
            java.io.File(context.filesDir, "yolculuk.json").delete()
            (context.getSystemService(NOTIFICATION_SERVICE) as NotificationManager).cancel(2)
            context.stopService(Intent(context, JourneyService::class.java))
        }
    }
}
