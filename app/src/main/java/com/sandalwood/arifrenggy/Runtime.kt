package com.sandalwood.arifrenggy

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

object Runtime {
    @Volatile var routerProcess: Process? = null
    @Volatile var busy: Boolean = false

    fun routerUp(): Boolean = runCatching {
        val conn = URL("http://127.0.0.1:20128/v1/models").openConnection() as HttpURLConnection
        conn.connectTimeout = 1500; conn.readTimeout = 1500
        conn.responseCode in 200..499
    }.getOrDefault(false)

    fun fetchModels(): List<String> = runCatching {
        val conn = URL("http://127.0.0.1:20128/v1/models").openConnection() as HttpURLConnection
        conn.connectTimeout = 3000; conn.readTimeout = 5000
        val text = conn.inputStream.bufferedReader().readText()
        Regex(""""id"\s*:\s*"([^"]+)"""").findAll(text).map { it.groupValues[1] }.distinct().toList()
    }.getOrDefault(emptyList())

    fun startRouter(c: Context, onLine: (String) -> Unit): Boolean {
        if (routerUp()) { onLine("9Router sudah jalan di port 20128"); return true }
        return runCatching {
            val p = Engine.shell(c, "exec 9router")
            routerProcess = p
            Thread { runCatching { p.inputStream.bufferedReader().forEachLine { onLine(it) } } }.start()
            repeat(60) { if (routerUp()) return true; Thread.sleep(1000) }
            onLine("9Router belum menjawab setelah 60 detik")
            false
        }.getOrElse { onLine("9Router gagal start: ${it.message}"); false }
    }

    fun installRouter(c: Context, onLine: (String) -> Unit): Boolean {
        if (Engine.runShell(c, "command -v 9router >/dev/null && 9router --version || true", onLine) &&
            File(Engine.rootfs(c), "usr/local/bin/9router").exists()) return true
        onLine("Memasang Node.js dan 9Router…")
        return Engine.runShell(c,
            "export DEBIAN_FRONTEND=noninteractive; " +
            "(command -v node >/dev/null || (apt-get update && apt-get install -y --no-install-recommends nodejs npm)) && " +
            "node --version && npm install -g 9router && command -v 9router",
            onLine)
    }

    fun hermesInstalled(c: Context): Boolean =
        File(Engine.rootfs(c), "root/.local/bin/hermes").exists() ||
        File(Engine.rootfs(c), "usr/local/bin/hermes").exists()

    fun installHermes(c: Context, onLine: (String) -> Unit): Boolean {
        if (hermesInstalled(c)) { onLine("Hermes sudah terpasang"); return true }
        onLine("Memasang Hermes…")
        val ok = Engine.runShell(c,
            "curl -fsSL https://hermes-agent.nousresearch.com/install.sh | bash",
            onLine)
        return ok && hermesInstalled(c)
    }

    fun configureHermes(c: Context, model: String, routerKey: String) {
        val dir = File(Engine.rootfs(c), "root/.hermes"); dir.mkdirs()
        File(dir, "config.yaml").writeText(HermesConfig.yaml(model))
        File(dir, ".env").writeText("SANDALWOOD_ROUTER_KEY=$routerKey\n")
        val ws = File(Engine.rootfs(c), "root/workspace"); ws.mkdirs()
        File(ws, "AGENTS.md").writeText(SystemPrompt.TEXT)
    }

    fun askHermes(c: Context, prompt: String, approveDangerous: Boolean, onLine: (String) -> Unit): String {
        val promptFile = File(Engine.rootfs(c), "root/workspace/.sandalwood-prompt.txt")
        promptFile.parentFile?.mkdirs(); promptFile.writeText(prompt)
        val yolo = if (approveDangerous) "--yolo " else ""
        val out = StringBuilder()
        Engine.runShell(c,
            "cd /root/workspace && hermes $yolo chat -Q --query-file /root/workspace/.sandalwood-prompt.txt",
            ) { line -> out.appendLine(line); onLine(line) }
        return out.toString().trim()
    }
}

class AgentService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("agent", "Agent", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE)
        val notif: Notification = NotificationCompat.Builder(this, "agent")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("Sandalwood Agent")
            .setContentText("Ubuntu, 9Router, dan agent jalan di latar belakang")
            .setContentIntent(open).setOngoing(true).build()
        if (Build.VERSION.SDK_INT >= 34)
            startForeground(1, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        else startForeground(1, notif)
        Thread { if (Engine.installed(this)) Runtime.startRouter(this) {} }.start()
        return START_STICKY
    }
    companion object {
        fun start(c: Context) {
            val i = Intent(c, AgentService::class.java)
            if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i) else c.startService(i)
        }
        fun notifyDone(c: Context, text: String) {
            val nm = c.getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(NotificationChannel("done", "Selesai", NotificationManager.IMPORTANCE_DEFAULT))
            val open = PendingIntent.getActivity(c, 1, Intent(c, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
            nm.notify(2, NotificationCompat.Builder(c, "done")
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle("Agent selesai").setContentText(text.take(120))
                .setContentIntent(open).setAutoCancel(true).build())
        }
    }
}
