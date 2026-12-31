package com.memecoin.signalpro

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

private data class ActiveTrade(
    val original: Signal,
    var tp1Notified: Boolean = false
)

class SignalMonitorService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var scanner: SignalVm
    private val activeTrades = LinkedHashMap<String, ActiveTrade>()
    private val closedKeys = HashSet<String>()
    private lateinit var notifications: NotificationManager

    override fun onCreate() {
        super.onCreate()
        createChannel()
        notifications = getSystemService(NotificationManager::class.java)
        scanner = SignalVm()
        startForeground(NOTIFICATION_ID, buildNotification("Сканер активен · поиск сигналов 100/100"))
        scope.launch {
            while (isActive) {
                try {
                    scanner.scan()
                    while (scanner.loading) delay(500)
                    // Do not invalidate trades when the full market scan failed.
                    if (scanner.error.isBlank()) processSuccessfulScan(scanner.signals)
                    updateNotification("Проверено пар: ${scanner.scanned} · активных сделок: ${activeTrades.size}")
                } catch (_: Exception) {
                    updateNotification("Ожидание сети · активные сделки сохранены")
                }
                delay(60_000L)
            }
        }
    }

    private fun processSuccessfulScan(signals: List<Signal>) {
        val qualified = signals.filter {
            it.score == 100 && it.strength == "STRONG" &&
                it.verdict == "МОЖНО РАССМАТРИВАТЬ" && it.antiTrapPassed
        }
        val current = qualified.associateBy { "${it.symbol}:${it.side}" }
        // Keep completed trades suppressed while the same setup remains continuously qualified.
        closedKeys.retainAll(current.keys)

        // Existing trades retain their original entry/TP/SL levels.
        val iterator = activeTrades.iterator()
        while (iterator.hasNext()) {
            val (key, trade) = iterator.next()
            val live = current[key]
            if (live == null) {
                finishTrade(key, trade, "СИГНАЛ ОТМЕНЁН", "Условия входа больше не подтверждаются. Сопровождение прекращено.")
                iterator.remove()
                continue
            }

            val s = trade.original
            val price = live.price
            val tp2Hit = if (s.side == "LONG") price >= s.tp2 else price <= s.tp2
            val stopHit = if (s.side == "LONG") price <= s.stop else price >= s.stop
            val tp1Hit = if (s.side == "LONG") price >= s.tp1 else price <= s.tp1

            when {
                stopHit -> {
                    finishTrade(key, trade, "STOP достигнут", "Цена: ${fmt(price)} · STOP: ${fmt(s.stop)}")
                    closedKeys.add(key)
                    iterator.remove()
                }
                tp2Hit -> {
                    finishTrade(key, trade, "TP2 достигнут", "Цена: ${fmt(price)} · TP2: ${fmt(s.tp2)}")
                    closedKeys.add(key)
                    iterator.remove()
                }
                tp1Hit && !trade.tp1Notified -> {
                    trade.tp1Notified = true
                    notifyActiveTrade(key, trade, price, "TP1 достигнут · продолжаю сопровождение до TP2/STOP", alert = true)
                }
                else -> notifyActiveTrade(key, trade, price, if (trade.tp1Notified) "TP1 достигнут · сопровождение продолжается" else "Сделка активна · выход динамический", alert = false)
            }
        }

        // New qualified signals only. One notification per active signal.
        qualified.forEach { signal ->
            val key = "${signal.symbol}:${signal.side}"
            if (!activeTrades.containsKey(key) && !closedKeys.contains(key)) {
                val trade = ActiveTrade(signal)
                activeTrades[key] = trade
                notifyActiveTrade(key, trade, signal.price, "НОВЫЙ СИГНАЛ 100/100 · можно рассматривать вход", alert = true)
            }
        }
    }

    private fun finishTrade(key: String, trade: ActiveTrade, title: String, details: String) {
        val id = notificationId(key)
        notifications.cancel(id)
        val s = trade.original
        val text = "${s.symbol} ${s.side} · $title"
        val n = signalBuilder(text, "$details\nВход: ${fmt(s.entry)} · STOP: ${fmt(s.stop)} · TP1: ${fmt(s.tp1)} · TP2: ${fmt(s.tp2)}")
            .setAutoCancel(true)
            .setOngoing(false)
            .build()
        notifications.notify(id, n)
    }

    private fun notifyActiveTrade(key: String, trade: ActiveTrade, price: Double, status: String, alert: Boolean) {
        val s = trade.original
        val text = "${s.symbol} ${s.side} · 100/100 · $status"
        val details = "$text\nТекущая цена: ${fmt(price)}\nВход: ${fmt(s.entry)}\nSTOP: ${fmt(s.stop)}\nTP1: ${fmt(s.tp1)} · TP2: ${fmt(s.tp2)}\nСоздан: ${s.createdAt.take(19).replace("T", " ")}\nВыход: динамически до TP2/STOP или отмены условий входа."
        val n = signalBuilder(text, details)
            .setOngoing(true)
            .setAutoCancel(false)
            .setOnlyAlertOnce(!alert)
            .build()
        notifications.notify(notificationId(key), n)
    }

    private fun signalBuilder(title: String, body: String): NotificationCompat.Builder {
        val open = Intent(this, MainActivity::class.java)
        val pending = PendingIntent.getActivity(this, 0, open,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(title)
            .setContentText(body.lineSequence().firstOrNull() ?: title)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setContentIntent(pending)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
    }

    private fun notificationId(key: String): Int = key.hashCode().let { if (it == NOTIFICATION_ID) it + 10000 else it }

    private fun fmt(value: Double): String = "%.8g".format(value)

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(CHANNEL_ID, "Сигналы Bybit", NotificationManager.IMPORTANCE_HIGH)
            channel.description = "Сигналы 100/100 и сопровождение TP/SL"
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun buildNotification(text: String): Notification {
        val open = Intent(this, MainActivity::class.java)
        val pending = PendingIntent.getActivity(this, 0, open,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_popup_sync)
            .setContentTitle("MEMECOIN AI SIGNAL PRO")
            .setContentText(text)
            .setContentIntent(pending)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }

    private fun updateNotification(text: String) {
        notifications.notify(NOTIFICATION_ID, buildNotification(text))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY
    override fun onDestroy() { scope.cancel(); super.onDestroy() }
    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val CHANNEL_ID = "memecoin_signals"
        private const val NOTIFICATION_ID = 7101
    }
}
