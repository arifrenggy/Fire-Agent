package com.sandalwood.arifrenggy

import android.content.Context
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.zip.GZIPInputStream

object TarSafety {
    fun isSafe(dest: File, name: String): Boolean =
        File(dest, name).canonicalPath.startsWith(dest.canonicalPath + File.separator) ||
            File(dest, name).canonicalPath == dest.canonicalPath
}

object Engine {
    const val UBUNTU_URL =
        "https://cdimage.ubuntu.com/ubuntu-base/releases/24.04/release/ubuntu-base-24.04.5-base-arm64.tar.gz"
    const val UBUNTU_SHA = "a91d5a93010193712d346d761372b7c9db6dfcf093893161c64ca107f05914f2"
    const val BASE_PACKAGES = "fish nano curl wget ca-certificates git unzip zip procps iproute2 gnupg python3"
    const val ENGINE_VERSION = "0.5.13"
    @Volatile var installCancelled = false

    /** fire_engine package modules installed next to engine.py (0.4.3
     * split). A Python test asserts this list matches the asset files,
     * so a new module cannot ship uninstalled or vice versa. */
    val ENGINE_MODULES = listOf(
        "__init__.py", "approval_crypto.py", "context.py",
        "memory_review.py", "permissions.py", "plugin_catalog.py",
        "providers.py", "redaction.py", "scheduling.py",
        "stream_parser.py", "tool_calls.py", "tools_schema.py",
        "ui_validation.py", "verification.py", "vision.py",
        "web.py", "mcp.py", "yaml_config.py")

    fun rootfs(c: Context) = File(c.filesDir, "ubuntu")
    fun installed(c: Context) = File(rootfs(c), "etc/os-release").exists()
    fun nativeDir(c: Context) = c.applicationInfo.nativeLibraryDir
    fun prootTmpDir(c: Context): File = File(c.cacheDir, "proot-tmp").apply { mkdirs() }

    fun prootOk(c: Context): String = runCatching {
        val pb = ProcessBuilder(File(nativeDir(c), "libproot.so").absolutePath, "--version")
        pb.environment()["PROOT_LOADER"] = File(nativeDir(c), "libproot-loader.so").absolutePath
        pb.environment()["PROOT_TMP_DIR"] = prootTmpDir(c).absolutePath
        pb.redirectErrorStream(true)
        val p = pb.start(); val out = p.inputStream.bufferedReader().readText(); p.waitFor()
        out.lineSequence().firstOrNull() ?: "PRoot runs"
    }.getOrElse { "PRoot not available: ${it.message}" }

    fun basePackagesReady(c: Context): Boolean {
        if (!installed(c)) return false
        val root = rootfs(c)
        return listOf("usr/bin/fish", "usr/bin/curl", "usr/bin/nano", "usr/bin/git",
            "usr/bin/wget", "usr/bin/unzip", "usr/bin/zip", "usr/bin/ps", "usr/sbin/ip", "usr/bin/gpg", "usr/bin/python3")
            .all { File(root, it).exists() }
    }

    fun installUbuntu(c: Context, onProgress: (String) -> Unit,
                      onDownload: (doneBytes: Long, totalBytes: Long, percent: Int) -> Unit = { _, _, _ -> }): Result<Unit> = runCatching {
        installCancelled = false
        val archive = File(c.cacheDir, "ubuntu-base.tar.gz")
        onProgress("Mengunduh Ubuntu 24.04 ARM64 (sekitar 30 MB)…")
        // Mobile carriers often strip Content-Length through a proxy, which
        // used to freeze the percent at nothing. Ask for the size with HEAD
        // first; if it is still unknown, report honest megabytes instead of
        // a fake percent.
        var total = runCatching {
            val head = URL(UBUNTU_URL).openConnection() as HttpURLConnection
            head.requestMethod = "HEAD"
            head.connectTimeout = 30000; head.readTimeout = 30000
            val len = if (head.responseCode == 200) head.contentLengthLong else -1L
            head.disconnect(); len
        }.getOrDefault(-1L)
        val conn = URL(UBUNTU_URL).openConnection() as HttpURLConnection
        conn.connectTimeout = 30000; conn.readTimeout = 60000
        // Resume a partial download after a process kill instead of starting
        // from zero; the server supports byte ranges.
        var startAt = 0L
        var skipDownload = total > 0 && archive.length() == total
        if (!skipDownload) {
            val partial = archive.length()
            if (partial > 0) conn.setRequestProperty("Range", "bytes=$partial-")
            when (conn.responseCode) {
                206 -> {
                    startAt = partial
                    conn.getHeaderField("Content-Range")?.substringAfterLast('/')?.toLongOrNull()
                        ?.takeIf { it > 0 }?.let { total = it }
                    onProgress("Melanjutkan unduhan dari ${startAt / 1048576} MB…")
                }
                416 -> {
                    // Range not satisfiable: the archive is already at or past
                    // the end. Assume it is complete; the checksum verifies.
                    total = partial; skipDownload = true
                }
                else -> {
                    if (partial > 0) archive.delete()
                    if (conn.contentLengthLong > 0) total = conn.contentLengthLong
                }
            }
        }
        if (!skipDownload) conn.inputStream.use { input ->
                FileOutputStream(archive, startAt > 0).use { out ->
                    val buf = ByteArray(65536); var done = 0L; var lastPct = -1; var lastMb = -1L
                    while (true) {
                        val n = input.read(buf); if (n < 0) break
                        check(!installCancelled) { "Unduhan dibatalkan" }
                        out.write(buf, 0, n); done += n
                        val abs = startAt + done
                        val pct = if (total > 0) (abs * 100 / total).toInt() else -1
                        val mb = abs / 1048576
                        if (pct != lastPct || (pct < 0 && mb != lastMb)) {
                            lastPct = pct; lastMb = mb
                            onDownload(abs, total, pct)
                            if (pct >= 0 && pct % 10 == 0) onProgress("Mengunduh Ubuntu… $pct%")
                        }
                    }
                    onDownload(startAt + done, total, if (total > 0) 100 else -1)
                }
            }
        onProgress("Memverifikasi SHA-256…")
        val digest = MessageDigest.getInstance("SHA-256")
        archive.inputStream().use { val buf = ByteArray(65536); while (true) { val n = it.read(buf); if (n < 0) break; digest.update(buf, 0, n) } }
        val sha = digest.digest().joinToString("") { "%02x".format(it) }
        if (sha != UBUNTU_SHA) {
            // A bad archive must not poison the next retry or the Range resume.
            archive.delete()
            throw IllegalStateException("Checksum tidak cocok; unduhan dibuang. Coba lagi untuk mengunduh ulang bersih.")
        }
        onProgress("Mengekstrak Ubuntu…")
        val staging = File(c.filesDir, "ubuntu.staging"); staging.deleteRecursively(); staging.mkdirs()
        extractTarGz(archive, staging)
        rootfs(c).deleteRecursively()
        check(staging.renameTo(rootfs(c))) { "Ubuntu gagal dipindahkan ke tempatnya" }
        prepareRootfs(c)
        archive.delete()
        onProgress("Memasang paket dasar (fish, curl, nano, git…)…")
        check(ensureBasePackages(c, onProgress)) {
            "Ubuntu terunduh, tetapi paket dasar gagal dipasang. Periksa koneksi lalu coba lagi; Ubuntu tidak diunduh ulang."
        }
        onProgress("Ubuntu terpasang")
    }

    fun engineReady(c: Context): Boolean =
        installed(c) && basePackagesReady(c) &&
            File(rootfs(c), "root/sandalwood/engine.py").exists() &&
            ENGINE_MODULES.all {
                File(rootfs(c), "root/sandalwood/fire_engine/$it").exists() } &&
            File(rootfs(c), "root/sandalwood/VERSION").let {
                it.exists() && it.readText().trim() == ENGINE_VERSION }

    /** Writes the single-process engine into Ubuntu. No second gateway.
     * Since 0.4.3 the engine is engine.py plus the fire_engine package;
     * the package directory is replaced wholesale so a module removed
     * or renamed in a newer version cannot linger as stale code. */
    fun installEngine(c: Context, onProgress: (String) -> Unit): Boolean = runCatching {
        val dir = File(rootfs(c), "root/sandalwood"); dir.mkdirs()
        c.assets.open("engine.py").use { input ->
            File(dir, "engine.py").outputStream().use { input.copyTo(it) } }
        val pkg = File(dir, "fire_engine")
        pkg.deleteRecursively(); pkg.mkdirs()
        for (module in ENGINE_MODULES) {
            c.assets.open("fire_engine/$module").use { input ->
                File(pkg, module).outputStream().use { input.copyTo(it) } }
        }
        File(dir, "__pycache__").deleteRecursively()
        File(dir, "VERSION").writeText(ENGINE_VERSION + "\n")
        val ws = File(rootfs(c), "root/workspace"); ws.mkdirs()
        // Agent-facing files: config, session/plugins folders, log,
        // release notes, version file.
        syncAgentFiles(c, force = true)
        // Only seed AGENTS.md once: reinstalling the engine must not
        // erase the user's own edits to it (audit 16).
        File(ws, "AGENTS.md").takeIf { !it.exists() }
            ?.writeText(SystemPrompt.TEXT)
        onProgress("Mesin agent terpasang")
        engineReady(c)
    }.getOrElse { onProgress("Mesin gagal dipasang: ${it.message}"); false }


    private fun sha256(text: String): String =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray())
            .joinToString("") { "%02x".format(it) }

    /** Write only when the content differs, so the heartbeat monitor
     *  can re-sync every 10 seconds without wearing storage or moving
     *  mtimes the agent might check. */
    fun writeIfChanged(file: File, text: String): Boolean {
        if (runCatching { file.readText() }.getOrNull() == text) return true
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(text)
        if (!tmp.renameTo(file)) {
            file.writeText(text)
            tmp.delete()
        }
        return file.readText() == text
    }

    /**
     * Write the agent-facing files inside Ubuntu: config.yaml + config.json
     * (every non-secret setting), truthful release_notes.md,
     * /etc/fire_agent_version, heartbeat/cache/session pointers, and the
     * session/plugins folders. A config.yaml the agent edited by hand is
     * preserved unless force is set (settings saved in the app, or an
     * approved agent change): the generated-hash header tells them apart.
     *
     * Each file is attempted independently and failures are returned and
     * logged, never swallowed: the old single runCatching meant one
     * failure silently skipped every remaining file, and because
     * startEngine returned early while the engine answered, the sync
     * never retried — verification then found folders without files.
     * Returns the list of failures (empty when everything is in place).
     */
    fun syncAgentFiles(c: Context, force: Boolean = false): List<String> {
        if (!installed(c)) return listOf("Ubuntu belum terpasang")
        val failures = mutableListOf<String>()
        fun attempt(label: String, block: () -> Unit) {
            runCatching(block).onFailure {
                failures += "$label: ${it.message ?: it.javaClass.simpleName}"
            }
        }
        val store = Store(c)
        val home = File(rootfs(c), "root/.fire-agent")
        attempt("folder sesi") { check(File(home, "session").mkdirs() ||
            File(home, "session").isDirectory) { "gagal dibuat" } }
        attempt("folder plugin") { check(File(home, "plugins").mkdirs() ||
            File(home, "plugins").isDirectory) { "gagal dibuat" } }
        attempt("folder screenshots") {
            val dir = File(rootfs(c), "root/workspace/screenshots")
            check(dir.mkdirs() || dir.isDirectory) { "gagal dibuat" } }
        attempt("config.yaml") {
            val body = AgentConfigYaml.build(store)
            val yaml = File(home, "config.yaml")
            val existing = if (yaml.exists()) yaml.readText() else ""
            val header = Regex("(?m)^# generated-sha256: ([0-9a-f]{64})\n")
                .find(existing)
            val generatedIntact = header != null &&
                sha256(existing.substring(header.range.last + 1)) ==
                    header.groupValues[1]
            if (force || existing.isBlank() || generatedIntact) {
                check(writeIfChanged(yaml,
                    "# generated-sha256: ${sha256(body)}\n" + body)) {
                    "isi tidak sama sesudah ditulis" }
            }
        }
        attempt("config.json") {
            check(writeIfChanged(File(home, "config.json"),
                store.settingsSnapshot().toString(2) + "\n")) {
                "isi tidak sama sesudah ditulis" }
        }
        attempt("release_notes.md") {
            check(writeIfChanged(File(home, "release_notes.md"),
                releaseNotes())) { "isi tidak sama sesudah ditulis" }
        }
        attempt("fire_agent_version") {
            check(writeIfChanged(File(rootfs(c), "etc/fire_agent_version"),
                "Fire Agent $ENGINE_VERSION\nengine $ENGINE_VERSION\n")) {
                "isi tidak sama sesudah ditulis" }
        }
        attempt("cache.json") {
            val cache = File(home, "cache.json")
            if (!cache.exists()) check(writeIfChanged(cache, "{}\n")) {
                "gagal dibuat" }
        }
        attempt("session/current.json") {
            val pointer = File(home, "session/current.json")
            if (!pointer.exists()) {
                val id = store.currentSessionId
                check(writeIfChanged(pointer,
                    "{\"sessionId\":\"$id\",\"status\":" +
                        "\"belum ada sesi\",\"updatedAt\":0}\n")) {
                    "gagal dibuat" }
            }
        }
        attempt("plugins/README.md") {
            val readme = File(home, "plugins/README.md")
            if (!readme.exists()) check(writeIfChanged(readme,
                pluginReadme())) { "gagal dibuat" }
        }
        attempt("plugin contoh") { installExamplePlugins(home) }
        attempt("agent.log") {
            val log = File(home, "agent.log")
            if (!log.exists()) check(writeIfChanged(log, "")) {
                "gagal dibuat" }
        }
        attempt("approvals.log") {
            val log = File(home, "approvals.log")
            if (!log.exists()) check(writeIfChanged(log, "")) {
                "gagal dibuat" }
        }
        attempt("memory.json") {
            val memory = File(home, "memory.json")
            if (!memory.exists()) check(writeIfChanged(memory,
                "{\"currentTask\":\"\",\"step\":\"\",\"notes\":[]}\n")) {
                "gagal dibuat" }
        }
        attempt("schedules.json") {
            val schedules = File(home, "schedules.json")
            if (!schedules.exists()) check(writeIfChanged(schedules, "[]\n")) {
                "gagal dibuat" }
        }
        attempt("folder skill/proses/checkpoint") {
            listOf("skills", "process-logs", "checkpoints").forEach {
                val dir = File(home, it)
                check(dir.mkdirs() || dir.isDirectory) { "gagal dibuat" }
            }
        }
        attempt("MEMORY.md") {
            val file = File(home, "MEMORY.md")
            if (!file.exists()) check(writeIfChanged(file,
                "# Memory\n\nCatatan agent lintas sesi.\n")) {
                "gagal dibuat" }
        }
        attempt("USER.md") {
            val file = File(home, "USER.md")
            if (!file.exists()) check(writeIfChanged(file,
                "# User\n\nPreferensi pengguna yang dinyatakan.\n")) {
                "gagal dibuat" }
        }
        attempt("processes.json") {
            val file = File(home, "processes.json")
            if (!file.exists()) check(writeIfChanged(file, "[]\n")) {
                "gagal dibuat" }
        }
        attempt("todo.json") {
            val file = File(home, "todo.json")
            if (!file.exists()) check(writeIfChanged(file, "[]\n")) {
                "gagal dibuat" }
        }
        attempt("phone_status.json") {
            // Fresh every sync (heartbeat cycle is 10 seconds): the
            // agent must never plan heavy work from a stale battery.
            val file = File(home, "phone_status.json")
            file.parentFile?.mkdirs()
            file.writeText(PhoneStatus.snapshot(c).toString(2) + "\n")
        }
        if (failures.isNotEmpty()) {
            // Leave the evidence where the agent and the log viewer can
            // read it instead of failing silently again.
            runCatching {
                File(home, "agent.log").appendText(
                    "sinkron gagal: ${failures.joinToString("; ")}\n")
            }
        }
        return failures
    }

    private fun releaseNotes(): String = """
        # Fire Agent - Release Notes

        ## v$ENGINE_VERSION

        - Perbaikan Groq 403 0.5.9: daftar model Groq gagal
          dimuat dengan HTTP 403 error 1010 karena permintaan
          engine memakai identitas bawaan Python yang ditolak
          Cloudflare di depan Groq, padahal API key-nya benar.
          Sekarang semua provider menerima identitas aplikasi
          Fire-Agent, OpenCode tetap identitasnya sendiri, untuk
          daftar model dan chat. Versi engine ikut naik supaya
          file engine baru benar-benar terpasang ulang di HP.

        - Keamanan dan kartu persetujuan 0.4.9: terminal ketat,
          menulis/menghapus di luar workspace, upload, dan
          menjalankan unduhan selalu meminta kartu persetujuan,
          membaca kunci privat ditolak. Izin dibagi 3 tingkat di
          kartu: Sekali saja, Selalu untuk tindakan yang sama,
          dan Total hanya untuk sesi chat ini. Kartu menampilkan
          isi lengkap yang bisa digulir. Notifikasi persetujuan
          punya tombol Setujui (sekali saja) dan Tolak. Keputusan
          yang gagal terkirim memunculkan lagi popup untuk coba
          lagi. Status API key yang tidak terbaca tampil jujur
          dan providernya tidak masuk pemilih model; API key bisa
          diputuskan dari halaman provider.
        - Agent bisa mengenali gambar upload 0.4.8: gambar jpg,
          png, webp, dan gif yang dilampirkan di chat tampil
          sebagai thumbnail sebelum dan sesudah dikirim, lalu
          dikirim ke model sebagai konten gambar bila model
          terpilih mendukung vision (maksimal 4 gambar, 5 MB per
          gambar). Tombol model menandai model yang dikenal bisa
          gambar atau teks saja; model teks saja diberi tahu
          terus terang bahwa ia tidak bisa melihat gambar, bukan
          pura-pura melihat. Format gambar lain tetap disalin ke
          workspace tapi tidak dikirim sebagai gambar ke model.
        - Provider gratis baru, parser, sessions 0.4.7: GLM,
          Gemini, Cohere, dan NVIDIA NIM bisa disambungkan di
          Pengaturan > Provider, urutannya mengikuti 9Router
          (OpenRouter, GLM, Gemini, Groq, Cohere, NVIDIA NIM,
          OpenCode, Antigravity). Model picker hanya menampilkan
          model gratis; OpenRouter sekarang juga hanya model
          berharga nol atau berakhiran :free. Cohere dan NVIDIA
          memakai key trial dengan batasnya, tertulis di hint
          masing-masing. Kartu tool multi-baris sekarang tersimpan
          persis (command, output, status, durasi) dan sesi lama
          tetap terbaca. Run yang gagal sesudah sebagian teks
          muncul tetap menyimpan teks, kartu tool, lalu pesan
          gagalnya, di chat maupun jadwal. sessions.json ditulis
          dengan kunci dan cara atomik plus backup; file rusak
          dikarantina, bukan ditimpa. Timeline chat dan jadwal
          disimpan bertahap selama run berjalan, jadi teks dan
          kartu yang sudah tampil tidak hilang kalau aplikasi mati
          di tengah jalan.
        - Model picker semua model 0.5.5: picker kini menampilkan
          semua model provider terhubung. Gratis di atas,
          berbayar/tidak terverifikasi di bawah, dengan label
          "free" atau "bisa berbayar, tidak terverifikasi". OpenRouter
          memakai harga nol atau :free; Gemini memakai Flash/Gemma
          gratis dan model chat berbayar, sedangkan non-chat
          (tts/image/embedding/veo/imagen) tetap tidak muncul.
          GLM/Cohere memakai list static free/trial dan sisanya di
          bawah; NVIDIA memakai allowlist Free Endpoint dan sisanya
          di bawah; Groq/OpenCode menampilkan semua model dengan
          gratis yang diketahui di atas. Versi 0.5.5 / versionCode 37.
        - Provider, model picker, upload, approval pop-up 0.4.6:
          Pengaturan > Provider hanya menyambungkan akun dan
          menampilkan status terhubung. Model utama dan model
          cadangan dipilih dari pemilih kecil di atas kolom chat,
          hanya dari provider yang sudah terhubung; Antigravity
          tidak masuk pemilih chat. File bisa dilampirkan di chat
          (maksimal 10 file, 25 MB per file), tampil sebagai chip
          sebelum dikirim, lalu disalin ke
          /root/workspace/uploads/<id-sesi>/ supaya agent bisa
          membacanya; salinan gagal menahan pengiriman. Persetujuan
          perintah berbahaya dan app_settings tampil sebagai
          pop-up ringkas di bagian bawah layar dengan Detail untuk
          perintah lengkap, bukan dialog besar. Label kartu tool
          menjadi Command/Argumen (ringkasan) dan Output
          (ringkasan): isinya ringkasan teredaksi, command maksimal
          300 karakter dan output maksimal 600 karakter.
        - Kartu tool menyela teks 0.4.5: urutan chat mengikuti
          kejadian sebenarnya (teks, kartu tool, teks berikutnya),
          live maupun sesudah sesi dibuka lagi, termasuk hasil
          jadwal latar.
        - Tab bawah dihapus 0.4.5: Chat tampil penuh tanpa tab
          Chat/Terminal/Pengaturan di bawah. Terminal hanya ada di
          menu titik tiga (⋯) di Chat, Pengaturan di menu samping
          (☰) dan menu titik tiga; tombol kembali di Terminal/Pengaturan dan
          tombol back HP kembali ke Chat (subhalaman Pengaturan
          kembali ke Pengaturan dulu).
        - Kartu command bisa dilipat 0.4.4: setiap tool call di chat
          (live maupun tersimpan di sesi) tampil sebagai baris
          tertutup berisi status, nama tool, dan ringkasan satu
          baris; ketuk untuk membuka kotak Command/Argumen
          (ringkasan) dan Output (ringkasan) dengan tombol salin,
          ketuk lagi untuk
          menutup. Default selalu tertutup supaya chat tidak penuh
          command dan output panjang.
        - Refactor 0.4.3 dari analisis agent di dalam: engine.py yang
          tadinya 4.550 baris dipecah jadi paket fire_engine (redaksi
          secret, config YAML, crypto persetujuan, izin/domain,
          provider, katalog plugin, validasi layar HP, verifikasi,
          kompresi konteks, skema tool, parser tool call, memory
          review, jadwal, parser streaming). engine.py tetap inti
          stateful dan API publiknya sama; aplikasi memasang seluruh
          paket dan membersihkan modul basi. Test Python naik dari
          48 ke 101, termasuk uji end-to-end HTTP chat dengan tool
          sungguhan. Perilaku untuk pengguna tidak berubah.
        - Memory otomatis 0.4.2 (pola Hermes): sesudah tiap giliran
          selesai, mesin meninjau percakapan di latar belakang dan
          menyimpan fakta yang layak ke MEMORY.md, USER.md, dan
          memory.json (tugas/langkah) tanpa menunggu agent memanggil
          tool memory. Giliran sepele dilewati, secret dan klaim
          belum terverifikasi tidak disimpan, entri duplikat tidak
          ditulis ulang. Sakelarnya di Pengaturan > Agent &
          konfigurasi > Memory otomatis (autoMemory).
        - Perbaikan total tool file & terminal 0.4.1: agent di dalam
          sempat mengklaim edit/buat file dan menjalankan perintah
          yang tidak pernah terjadi. Sekarang ada tool edit_file,
          list_files, search_files, dan delete_file (hapus selalu
          kartu persetujuan) di samping read_file, write_file, dan
          terminal. Mesin menahan jawaban aksi yang tidak memanggil
          tool sama sekali lalu memaksa panggilan tool sungguhan
          (pola Hermes), memarsing tool call yang dikirim model
          sebagai teks dan bentuk streaming provider yang berbeda,
          menerima ejaan argumen file_path/cmd, dan tidak lagi
          menyajikan cache untuk permintaan aksi. Tombol Uji tool
          file & terminal di Pengaturan > Agent & konfigurasi > Uji
          fitur membuktikan siklus tulis/baca/edit/daftar/cari/
          terminal/hapus langsung di mesin, tanpa model.
        - Tool calls terlihat 0.4.0: setiap tool yang benar-benar
          dipanggil agent tampil sebagai kartu di chat (nama,
          argumen ringkas, status jalan/selesai/gagal, hasil singkat)
          dan tersimpan di sesi, jadi klaim edit file bisa dicek dari
          kartu write_file/terminal yang sungguhan.
        - Mekanisme Hermes 0.4.0: verifikasi bukan lagi cuma aturan
          prompt. Mesin mencatat setiap edit file/perintah dan
          menahan jawaban akhir sampai ada bukti segar (baca ulang
          plus uji/build/curl marker untuk kode); klaim selesai
          tanpa bukti tidak sampai ke pengguna. Tool process adalah
          registry proses latar (start/list/log/stop/restart dengan
          pid, port, dan log tercatat; serve kedua dengan nama/port
          sama ditolak selagi yang pertama jalan). Tool skill
          menyimpan resep SKILL.md prosedural, todo persisten,
          checkpoint otomatis sebelum edit pertama dan bisa
          dipulihkan, session_search mencari isi sesi lama dengan
          FTS5, memory dua file terbatas MEMORY.md/USER.md, konteks
          sistem dibekukan per sesi, riwayat panjang dikompresi
          mesin tanpa panggilan model tambahan, dan tool yang tidak
          bisa dilayani HP saat ini tidak dikirim ke model.
        - Perbaikan 0.3.10: izin ACCESS_NETWORK_STATE ditambahkan dan
          status jaringan tidak lagi menggagalkan chat; agent wajib
          memverifikasi hasil kerja dengan bukti sebelum bilang
          selesai, dan server lokal (mis. php artisan serve) dibuka
          dari browser HP di http://127.0.0.1:<port> karena Ubuntu
          berbagi jaringan HP yang sama.
        - Heartbeat engine tiap 10 detik, restart otomatis bila crash.
          Buktinya di /root/.fire-agent/heartbeat.json (diperbarui mesin
          tiap 10 detik); monitornya sendiri ada di aplikasi Android,
          jadi tidak terlihat sebagai proses terpisah di Ubuntu.
        - Config tetap di /root/.fire-agent/config.yaml dan config.json.
        - Environment FIRE_AGENT_* di terminal dan proses tool/plugin.
        - Sesi tersimpan di /root/.fire-agent/session/<id>.json,
          penunjuk sesi terakhir di session/current.json.
        - Log di /root/.fire-agent/agent.log (secret disembunyikan).
        - Reload config tanpa restart: kirim SIGUSR1 ke proses engine,
          atau simpan pengaturan di aplikasi.
        - Timeout tool/persetujuan/provider dan batas langkah bisa diatur
          di Pengaturan > Agent & konfigurasi.
        - Mode chat dan mode latar belakang (dual mode).
        - Cache jawaban model lokal di file /root/.fire-agent/cache.json
          (bukan folder) untuk pertanyaan dan model yang sama; jawaban
          yang memakai tool tidak di-cache.
        - Plugin .py/.sh di /root/.fire-agent/plugins, jalan sebagai
          subprocess sesudah persetujuan pengguna (lihat plugins/README.md).
        - Tool app_settings: agent membaca semua pengaturan aplikasi dan
          mengubah yang boleh diubah sesudah kartu persetujuan pengguna.
          API key, token jembatan, dan kunci persetujuan tidak pernah
          dibuka ke agent; yang terlihat hanya status hasKey.
        - Izin perintah granular: daftar larangan (deny) selalu menang,
          daftar izin (allow) melewati kartu persetujuan hanya untuk
          perintah yang pengguna tulis sendiri di Pengaturan.
        - Versi mesin di /etc/fire_agent_version.
        - Plugin contoh halo.py dan waktu.sh dipasang sekali supaya
          plugin_halo dan plugin_waktu bisa langsung diuji; keduanya
          tetap meminta persetujuan pengguna sebelum jalan. Menghapus
          contoh tidak membuatnya dipasang ulang otomatis; pasang ulang
          dari Pengaturan > Agent & konfigurasi > Uji fitur.
        - Log persetujuan tersendiri di
          /root/.fire-agent/approvals.log: diminta, disetujui, ditolak,
          atau waktu habis. Isi perintah disensor dari secret.
        - Pencarian obrolan mencari judul dan isi pesan; obrolan bisa
          diekspor sebagai Markdown lewat menu samping.
        - Plugin bisa dimuat ulang dari Pengaturan > Agent &
          konfigurasi tanpa restart aplikasi; cache bisa dilihat
          jumlahnya dan dibersihkan dari halaman yang sama.
        - Persetujuan tampil sebagai dialog global di halaman mana pun,
          dan aplikasi juga menanyakan mesin tiap 2 detik apakah ada
          persetujuan yang menunggu, jadi dialog tidak bergantung pada
          satu event. Percobaan app_settings set tercatat di agent.log.
        - Mesin lama yang tertinggal sesudah update aplikasi dihentikan
          dari sisi aplikasi dan diganti versi sekarang; tombol Uji
          kartu persetujuan di Pengaturan > Agent & konfigurasi
          membuktikan dialog persetujuan tanpa bergantung pada model.
        - Verifikasi environment: jalankan `env | grep FIRE_AGENT` lewat
          tool terminal; variabelnya ada di proses tool/plugin dan
          terminal aplikasi, bukan di shell lain di luar keduanya.
        - Izin domain permanen: domain yang pengguna tulis di
          Pengaturan > Agent & konfigurasi (allowedDomains) membuat
          perintah unduh/unggah curl/wget/git/pip ke domain itu saja
          jalan tanpa kartu persetujuan tiap kali. Domain lain dan
          perintah merusak tetap meminta persetujuan.
        - Status HP asli di /root/.fire-agent/phone_status.json dan
          tool phone_status: baterai, RAM, penyimpanan, jaringan.
          Kuota data tidak dibuka Android, jadi tertulis tidak
          diketahui, bukan tebakan.
        - Tool notify mengirim notifikasi Android sekarang juga.
          Notifikasi lama tidak menumpuk basi: persetujuan dibatalkan
          sesudah dijawab, progress install dibatalkan saat selesai
          atau gagal, notifikasi agent berputar di lima slot dan
          kedaluwarsa sendiri.
        - Jadwal berulang lewat tool schedule (tiap N menit atau tiap
          hari HH:MM, sesudah persetujuan pengguna): aplikasi
          menjalankannya saat waktunya tiba, hasil masuk sesi baru
          dan notifikasi. File: /root/.fire-agent/schedules.json.
        - Memory lintas sesi lewat tool memory di
          /root/.fire-agent/memory.json: tugas berjalan, langkah,
          dan catatan disuntikkan ke konteks tiap chat.
        - Katalog plugin bawaan lewat tool plugin_catalog dan
          Pengaturan > Agent & konfigurasi > Katalog plugin: halo,
          waktu, teks, json_rapi, hitung, file_ringkas. Pasang/hapus
          oleh agent meminta kartu persetujuan; tidak ada pasang
          plugin dari URL. Menjalankan plugin tetap meminta
          persetujuan kecuali hash-nya diizinkan pengguna.
        - Layar HP lewat tool android_ui: screenshot ke
          /root/workspace/screenshots, baca isi layar (tree), ketuk
          label/titik, geser, ketik teks, tombol sistem, buka
          aplikasi. Perlu layanan aksesibilitas Fire Agent UI
          dinyalakan pengguna sendiri di Pengaturan Android >
          Aksesibilitas; tiap aksi selain status meminta kartu
          persetujuan. Kolom password tidak dibaca/diketik.
        """.trimIndent() + "\n"

    /**
     * Seed two harmless example plugins once. The marker means a user
     * who deletes an example does not get it back on every 10-second
     * re-sync; the settings test card can force a reinstall. Examples
     * are not allowlisted, so running one still needs the signed
     * approval card.
     */
    fun installExamplePlugins(home: File, force: Boolean = false): List<String> {
        val dir = File(home, "plugins").apply { mkdirs() }
        val marker = File(dir, ".contoh-v1")
        if (!force && marker.exists())
            return dir.listFiles()?.filter {
                it.isFile && (it.name.endsWith(".py") || it.name.endsWith(".sh"))
            }?.map { it.name }?.sorted() ?: emptyList()
        val examples = mapOf(
            "halo.py" to exampleHaloPlugin(),
            "waktu.sh" to exampleWaktuPlugin())
        for ((name, body) in examples) {
            val file = File(dir, name)
            if (force || !file.exists())
                check(writeIfChanged(file, body)) { "$name gagal dibuat" }
            file.setExecutable(true, false)
        }
        check(writeIfChanged(marker,
            "Contoh plugin Fire Agent terpasang sekali. " +
                "Hapus file contoh bila tidak mau; tidak dipasang ulang " +
                "otomatis.\n")) { "penanda contoh gagal dibuat" }
        return examples.keys.sorted()
    }

    private fun exampleHaloPlugin(): String = """
        # Contoh plugin Python: menyapa nama dari input JSON.
        import json
        import sys

        raw = sys.stdin.read() or (sys.argv[1] if len(sys.argv) > 1 else "{}")
        try:
            data = json.loads(raw)
        except Exception:
            data = {"input": raw}
        nama = data.get("nama") or data.get("name") or "Arif"
        print(json.dumps({
            "ok": True,
            "pesan": "Halo, %s! Plugin contoh Fire Agent jalan." % nama,
            "input": data,
        }, ensure_ascii=False))
        """.trimIndent() + "\n"

    private fun exampleWaktuPlugin(): String = """
        # Contoh plugin shell: melaporkan waktu dan folder kerja Ubuntu.
        printf '{"ok":true,"waktu":"%s","folder":"%s"}\n' "${'$'}(date -Is)" "${'$'}PWD"
        """.trimIndent() + "\n"

    private fun pluginReadme(): String = """
        # Plugin Fire Agent

        Taruh file .py atau .sh di folder ini. Plugin muncul sebagai tool
        plugin_<nama> untuk agent, jalan sebagai subprocess (bukan diimpor
        ke mesin), menerima JSON lewat stdin dan argv[1], folder kerja
        workspace, environment FIRE_AGENT_* tanpa secret.

        Menjalankan plugin meminta persetujuan pengguna dulu, kecuali
        SHA-256 file-nya ada di pluginAllowHashes pada pengaturan aplikasi.
        Baris komentar pertama file menjadi deskripsi tool.

        Contoh bawaan: halo.py (tool plugin_halo) dan waktu.sh
        (tool plugin_waktu). Keduanya dipasang sekali dan tetap
        meminta persetujuan sebelum jalan.

        Katalog plugin bawaan (halo, waktu, teks, json_rapi, hitung,
        file_ringkas) bisa dipasang/dihapus dari Pengaturan > Agent &
        konfigurasi > Katalog plugin, atau lewat tool plugin_catalog
        sesudah persetujuan pengguna. Tidak ada pasang dari URL.
        """.trimIndent() + "\n"

    fun ensureBasePackages(c: Context, onProgress: (String) -> Unit): Boolean {
        if (basePackagesReady(c)) return true
        val ok = runShell(c,
            "export DEBIAN_FRONTEND=noninteractive; apt-get update && apt-get install -y --no-install-recommends $BASE_PACKAGES",
            onProgress)
        if (ok) prepareRootfs(c)
        return ok && basePackagesReady(c)
    }

    fun runShell(c: Context, command: String, onLine: (String) -> Unit): Boolean = runCatching {
        val p = shell(c, command)
        p.inputStream.bufferedReader().forEachLine { onLine(it) }
        p.waitFor() == 0
    }.getOrElse { onLine("Error: ${it.message}"); false }

    fun shell(c: Context, command: String, env: Map<String, String> = emptyMap()): Process {
        prepareRootfs(c)
        val binds = mutableListOf("-b", "/dev", "-b", "/proc", "-b", "/sys",
            "-b", "${File(c.filesDir, "tmp").absolutePath}:/tmp")
        val phone = android.os.Environment.getExternalStorageDirectory()
        if (phone.canRead()) binds += listOf("-b", "${phone.absolutePath}:/root/phone")
        val argv = listOf(File(nativeDir(c), "libproot.so").absolutePath,
            "--link2symlink", "--kill-on-exit", "-r", rootfs(c).absolutePath, "-0") +
            binds + listOf("-w", "/root/workspace", "/bin/sh", "-lc", command)
        val pb = ProcessBuilder(argv)
        val hostKeys = setOf("PATH", "HOME", "USER", "LOGNAME", "TMPDIR", "HOSTNAME")
        for ((k, v) in env) {
            val key = k.uppercase()
            if (key in hostKeys || key.startsWith("LD_") || key.startsWith("PROOT_") ||
                key.startsWith("DYLD_") || key.startsWith("ANDROID_")) continue
            pb.environment()[k] = v
        }
        pb.environment()["PROOT_LOADER"] = File(nativeDir(c), "libproot-loader.so").absolutePath
        pb.environment()["PROOT_TMP_DIR"] = prootTmpDir(c).absolutePath
        pb.environment()["HOME"] = "/root"; pb.environment()["USER"] = "root"
        pb.environment()["LOGNAME"] = "root"; pb.environment()["HOSTNAME"] = "sandalwood"
        pb.environment()["PATH"] = "/root/.local/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
        pb.environment()["TMPDIR"] = "/tmp"; pb.environment()["PYTHONUNBUFFERED"] = "1"
        pb.redirectErrorStream(true)
        return pb.start()
    }

    fun prepareRootfs(c: Context) {
        val root = rootfs(c)
        if (!File(root, "etc/os-release").exists()) return
        listOf("tmp", "var/tmp", "root", "etc", "root/workspace", "root/.fire-agent",
            "var/lib/dpkg", "var/lib/dpkg/updates", "var/lib/dpkg/info",
            "var/lib/dpkg/triggers", "var/lib/apt/lists/partial",
            "var/cache/apt/archives/partial", "var/log/apt", "root/.fire-agent/session", "root/.fire-agent/plugins",
            "etc/apt/apt.conf.d", "etc/dpkg/dpkg.cfg.d", "usr/local").forEach {
            val d = File(root, it); d.mkdirs()
            d.setReadable(true, false); d.setWritable(true, false); d.setExecutable(true, false)
        }
        File(c.filesDir, "tmp").mkdirs(); prootTmpDir(c)
        listOf("var/lib/dpkg/status", "var/lib/dpkg/status-old").forEach { rel ->
            val f = File(root, rel)
            if (java.nio.file.Files.isSymbolicLink(f.toPath()) && !f.exists()) f.delete()
            if (f.exists()) { f.setReadable(true, false); f.setWritable(true, false) }
        }
        runCatching {
            File(root, "etc/apt/apt.conf.d/99sandalwood").writeText(
                "APT::Sandbox::User \"root\";\nAcquire::Languages \"none\";\n")
            File(root, "etc/dpkg/dpkg.cfg.d/99sandalwood").writeText("force-unsafe-io\n")
        }
        val resolv = File(root, "etc/resolv.conf")
        if (!resolv.exists() || resolv.readText().isBlank())
            runCatching { resolv.writeText("nameserver 1.1.1.1\nnameserver 8.8.8.8\n") }
        runCatching {
            val hosts = File(root, "etc/hosts")
            var text = if (hosts.exists()) hosts.readText() else ""
            if (!Regex("(?m)^127\\.0\\.0\\.1\\s+.*\\blocalhost\\b").containsMatchIn(text)) {
                if (text.isNotEmpty() && !text.endsWith("\n")) text += "\n"
                text += "127.0.0.1 localhost sandalwood\n"
            }
            if (!Regex("(?m)^::1\\s+.*\\blocalhost\\b").containsMatchIn(text))
                text += "::1 localhost ip6-localhost ip6-loopback\n"
            hosts.writeText(text)
            File(root, "etc/hostname").writeText("sandalwood\n")
        }
        // Android inherited GIDs need /etc/group entries or login shells warn.
        runCatching {
            val inherited = linkedSetOf<Int>()
            File("/proc/self/status").readLines()
                .filter { it.startsWith("Gid:") || it.startsWith("Groups:") }
                .forEach { line -> line.substringAfter(':').trim().split(Regex("\\s+"))
                    .mapNotNull { it.toIntOrNull() }.let { inherited.addAll(it) } }
            val groupFile = File(root, "etc/group")
            val existing = if (groupFile.exists()) groupFile.readText() else ""
            val knownGids = mutableSetOf<Int>(); val knownNames = mutableSetOf<String>()
            existing.lineSequence().forEach { line ->
                val parts = line.split(':')
                if (parts.size >= 3) { knownNames += parts[0]; parts[2].toIntOrNull()?.let { knownGids += it } }
            }
            val additions = inherited.filter { it > 0 && it !in knownGids }.map { gid ->
                var name = when (gid) { 3003 -> "inet"; 9997 -> "everybody"; else -> "android_gid_$gid" }
                if (name in knownNames) name = "android_gid_$gid"
                knownNames += name; "$name:x:$gid:"
            }
            if (additions.isNotEmpty()) {
                val prefix = if (existing.isEmpty() || existing.endsWith("\n")) existing else "$existing\n"
                groupFile.writeText(prefix + additions.joinToString("\n") + "\n")
            }
        }
        // Prompt always shows the full path, including / at the root.
        runCatching {
            val bashrc = File(root, "root/.bashrc")
            val managed = """
                # >>> Fire Agent terminal >>>
                export TERM=xterm-256color
                export COLORTERM=truecolor
                export PS1='\[\e[1;32m\]root@sandalwood\[\e[0m\]:\[\e[1;34m\]\w\[\e[0m\]# '
                if command -v dircolors >/dev/null 2>&1; then eval "$(dircolors -b)"; fi
                alias ls='ls --color=auto'
                alias ll='ls -alF --color=auto'
                alias la='ls -A --color=auto'
                alias grep='grep --color=auto'
                # <<< Fire Agent terminal <<<
            """.trimIndent() + "\n"
            val existing = if (bashrc.exists()) bashrc.readText() else ""
            val cleaned = existing.replace(
                Regex("(?s)# >>> Fire Agent terminal >>>.*?# <<< Fire Agent terminal <<<\n?"), "")
            bashrc.writeText(cleaned.trimEnd() + if (cleaned.isBlank()) managed else "\n\n" + managed)
            val profile = File(root, "root/.bash_profile")
            val profileText = if (profile.exists()) profile.readText() else ""
            if (!profileText.contains(".bashrc"))
                profile.writeText(profileText.trimEnd() +
                    if (profileText.isBlank()) "[ -f ~/.bashrc ] && . ~/.bashrc\n"
                    else "\n[ -f ~/.bashrc ] && . ~/.bashrc\n")
            val fishDir = File(root, "root/.config/fish"); fishDir.mkdirs()
            File(fishDir, "config.fish").writeText("""
                # Managed by Fire Agent. User additions belong in
                # ~/.config/fish/conf.d/ so updates keep them.
                set -g fish_greeting
                set -gx TERM xterm-256color
                set -gx COLORTERM truecolor
                function fish_prompt
                    set_color --bold green; printf 'root@sandalwood'; set_color normal
                    printf ':'; set_color --bold blue; printf '%s' (pwd); set_color normal
                    printf '# '
                end
                alias ll='ls -alF --color=auto'
                alias la='ls -A --color=auto'
            """.trimIndent() + "\n")
        }
    }

    private fun extractTarGz(archive: File, dest: File) {
        GZIPInputStream(BufferedInputStream(archive.inputStream())).use { gz ->
            val header = ByteArray(512)
            while (true) {
                var read = 0
                while (read < 512) { val n = gz.read(header, read, 512 - read); if (n < 0) break; read += n }
                if (read < 512) break
                if (header.all { it == 0.toByte() }) break
                fun str(off: Int, len: Int) = String(header, off, len).trim('\u0000', ' ')
                var name = str(0, 100)
                val prefix = str(345, 155); if (prefix.isNotEmpty()) name = "$prefix/$name"
                val size = str(124, 12).toLongOrNull(8) ?: 0L
                val type = header[156].toInt().toChar()
                check(TarSafety.isSafe(dest, name)) { "Jalur tidak aman di arsip" }
                val outFile = File(dest, name)
                when (type) {
                    '5' -> { outFile.mkdirs(); outFile.setReadable(true, false); outFile.setWritable(true, false); outFile.setExecutable(true, false) }
                    '0', '\u0000' -> {
                        outFile.parentFile?.mkdirs()
                        FileOutputStream(outFile).use { out ->
                            var remaining = size; val buf = ByteArray(65536)
                            while (remaining > 0) { val n = gz.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt()); if (n < 0) break; out.write(buf, 0, n); remaining -= n }
                        }
                        val mode = str(100, 8).toIntOrNull(8) ?: 420
                        outFile.setExecutable(mode and 73 != 0, false)
                        outFile.setReadable(true, false); outFile.setWritable(true, false)
                    }
                    '2' -> { outFile.parentFile?.mkdirs(); runCatching { java.nio.file.Files.createSymbolicLink(outFile.toPath(), java.nio.file.Paths.get(str(157, 100))) } }
                    else -> { var remaining = size; val buf = ByteArray(65536); while (remaining > 0) { val n = gz.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt()); if (n < 0) break; remaining -= n } }
                }
                val pad = (512 - (size % 512)) % 512
                var skipped = 0L; while (skipped < pad) { val n = gz.skip(pad - skipped); if (n <= 0) break; skipped += n }
            }
        }
    }
}
