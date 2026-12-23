# Rencana v3: Hermes CLI asli + 9Router asli, layar Android

> **Dibatalkan 23 Desember 2026.** Arif memutuskan 9Router tidak usah
> dipasang atau dijalankan; fitur provider dan model ditiru native di
> aplikasi dan mesin. Sejak 0.2.8 proses, paket, data, dan secret
> 9Router lama dihapus sekali saat aplikasi pertama jalan sesudah
> update. Dokumen di bawah ini catatan sejarah rencana yang dibatalkan,
> bukan arah pembangunan sekarang.

23 Des 2026. Menggantikan bagian mesin di planning v2 (`handover-fire-agent.txt`).
Aturan lain di handover tetap berlaku.

## Keputusan Arif

1. Pakai 9Router asli dan Hermes Agent CLI, digabung dalam Fire Agent.
2. Semua fitur 9Router harus ada.
3. Semua fitur dibuat sebagai layar Android, bukan dashboard web.

## Yang berubah dari v2

- `engine.py` diganti: Hermes (Python) untuk agent, 9Router (Node.js) untuk
  provider. Jadi dua proses, bukan satu.
- Daftar provider tidak lagi dibatasi empat.
- Logika routing tidak ditulis ulang. 9Router jalan di belakang, layar Android
  memanggil API-nya. Fitur baru dari upstream tetap perlu layar baru.

## Sudah dicoba (9router 0.6.5 dari npm, server x86, bukan di HP)

- Server jalan tanpa membuka dashboard. Login, daftar provider, daftar model,
  dan pembuatan kunci lokal berhasil lewat API.
- `/v1/chat/completions` wajib memakai kunci lokal.
- Memori proses server saat diam: sekitar 155 MB. Folder paket: 75 MB.
- Sumber (commit e6214d7): 24 halaman dashboard, 177 file rute API, 155 file
  di registry provider.

## Belum terbukti

- **Model gratis.** Tiga model `oc/` lewat 9Router gagal ("Model is
  unavailable"). Sepuluh model `-free` yang dipanggil langsung ke OpenCode Zen
  tanpa kunci dijawab 429, "Free usage limit reached. Free models work in
  OpenCode". Penyebabnya belum diketahui (IP server, batas harian, atau memang
  hanya untuk aplikasi OpenCode). Kiro dan Vertex belum dicoba karena butuh akun.
- Instalasi dan pemakaian RAM di Redmi 12C.
- Hermes di PRoot ARM64, dan jalur sambungan chat Android ke Hermes.

## Syarat teknis

- Node.js 22 ARM64 resmi (bawaan Ubuntu 24.04 versi 18, 9Router butuh 20.18+).
- 9Router diikat ke 127.0.0.1 (bawaannya 0.0.0.0).
- Password bawaan `123456` diganti acak per install.
- Hermes dipasang dengan `--skip-browser --skip-computer-use`, diarahkan ke
  `http://127.0.0.1:20128/v1`.

## Inventaris layar (dari halaman dashboard)

| Tahap | Halaman 9Router | Layar Android |
|---|---|---|
| 2 | providers, providers/new, providers/[id] | Provider, tambah, detail, login OAuth |
| 2 | endpoint | Endpoint dan kunci lokal |
| 2 | basic-chat | Digabung ke layar Chat |
| 3 | combos | Combo dan urutan cadangan |
| 3 | quota, usage, settings/pricing | Kuota, pemakaian, harga |
| 4 | token-saver, proxy-pools, console-log | Hemat token, proxy, log |
| 4 | profile, dashboard | Pengaturan 9Router dan ringkasan |
| 5 | media-providers (4 halaman) | Provider media |
| 5 | translator, skills, pxpipe | Penerjemah format, skill, pxpipe |
| 6 | cli-tools (2 halaman), mitm | Lihat catatan di bawah |

Rute API yang tidak punya halaman sendiri (tunnel, mcp, headroom, version, tag)
didata di tahap layar yang memakainya.

## Perlu diperiksa atau diputuskan

- **mitm**: kemungkinan butuh hak root; belum terbukti bisa di HP.
- **cli-tools**: untuk mengatur alat coding di komputer; banyak yang tidak ada di HP.
- **tunnel**: membuka 9Router ke internet, bertentangan dengan aturan handover
  "port hanya lokal". Perlu keputusan Arif sebelum dibuat.
- Login akun langganan lewat router pihak ketiga bisa melanggar ketentuan
  layanan dan membuat akun diblokir.

## Tahap

0. Uji di Redmi 12C: 9Router terpasang, dan **satu model gratis menjawab**.
1. Ganti mesin: 9Router + Hermes, chat lewat Hermes.
2 sampai 6. Layar sesuai tabel. Tiap layar: commit, push, CI hijau, uji di HP.

Tahap 1 tidak dimulai sebelum tahap 0 lulus.

## Keadaan tahap 0 (0.2.3)

Alat ujinya sudah ada di aplikasi, Pengaturan > Mesin > Uji tahap 0:

1. **Pasang Node 22 + 9Router 0.6.5**: Node ARM64 resmi diverifikasi
   checksum, 9Router dipin dari npm. Unduhan berjalan di HP, jadi
   memakai data seluler Arif.
2. **Jalankan & periksa**: 9Router diikat ke 127.0.0.1:20128 saja,
   password dashboard acak per install (tersimpan terenkripsi, bukan
   bawaan), login lewat API lokal, kunci lokal dibuat otomatis, jumlah
   provider dan model terbaca dari API.
3. **Uji satu model gratis**: model `-free`/`oc/` dicoba satu per satu
   lewat `/v1/chat/completions`; kegagalan tiap model ditampilkan apa
   adanya di status dan log yang bisa disalin.

Chat masih memakai Fire Engine sampai tahap 0 lulus di HP. Hasil uji
Arif (status + log) adalah bukti penutup tahap 0.

Sejak 0.2.3 kartu uji tahap 0 menampilkan loading saat langkah berjalan:
spinner, bar progres, tahap install yang sedang berjalan (periksa Node,
unduh Node 22 LTS, verifikasi checksum, ekstrak, pasang 9Router, periksa
versi), dan tombol **Lihat log** dengan log yang bisa dipilih dan disalin.
Popup install mesin juga punya tombol Lihat log yang sama; log-nya
tersimpan, jadi tetap ada sesudah aplikasi ditutup.
