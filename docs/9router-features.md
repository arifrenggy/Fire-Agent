# Fitur 9Router di Fire Agent

Dipetakan dari source 9Router v0.6.5 (MIT, decolua/9router), tag
`v0.6.5`: 177 file rute API, 15 halaman dashboard utama. Keputusan
Arif: semua fitur 9Router ada, sebagai layar Android, bukan dashboard
web, dan tidak ada install terpisah.

## Cara pasang dan jalan (sejak 0.2.7)

- 9Router **tidak dipasang terpisah**. Popup install mesin memasang
  Ubuntu, paket dasar, mesin agent, lalu Node.js 22 LTS ARM64
  (checksum terverifikasi) dan 9Router 0.6.5 (pin versi dari npm)
  dalam satu alur, dengan tahap dan log yang terlihat.
- Aplikasi lama yang belum punya 9Router mendapat popup yang sama
  saat dibuka; langkah yang sudah selesai dicek dari disk, tidak
  diunduh ulang.
- 9Router jalan bersama service latar belakang, terikat hanya ke
  `127.0.0.1:20128`, password acak per install yang dirotasi ke hash
  tersimpan 9Router (lihat audit kritis 1), kunci lokal dibuat
  otomatis dan tersimpan terenkripsi.
- Kode 9Router tidak disalin ke dalam APK: paketnya sekitar 75 MB dan
  berubah tiap rilis upstream. Yang disalin ke aplikasi adalah
  layarnya: Android memanggil API lokal 9Router, jadi fitur upstream
  tetap utuh dan update cukup menaikkan pin versi.
- Source v0.6.5 diunduh dan dibaca 2026-12-23 (tarball tag, commit
  `e6214d7`). Temuan yang diterapkan: launcher `cli/cli.js` dengan
  `--skip-update` tanpa TTY memaksa mode tray, yang mengunduh runtime
  systray ke `~/.9router/runtime` dan mencoba ikon tray desktop yang
  tidak bisa ada di HP. Karena itu aplikasi menjalankan proses anak
  yang sama seperti launcher: `node app/custom-server.js` dengan env
  `PORT`/`HOSTNAME=127.0.0.1`, `NODE_PATH` meniru
  `hooks/sqliteRuntime.js`, `DATA_DIR=/root/.9router`, batas heap
  768 MB (launcher memakai 6144). Satu proses Node lebih sedikit.
- Cek jalan memakai `GET /api/health` (`{ok:true}`), 200 saja, supaya
  layanan asing di port yang sama tidak terhitung 9Router.

## Inventaris fitur dan keadaan layarnya

| Fitur 9Router (halaman/API) | Layar Android | Keadaan |
|---|---|---|
| providers, providers/new, providers/[id] | Provider & Model (gabungan) | Sebagian: status, jumlah provider tersambung, model terbaca otomatis. Tambah provider OAuth/API key 9Router belum |
| basic-chat | Chat | Ada (Fire Engine; pindah ke 9Router sesudah model gratis terbukti) |
| endpoint, keys | Provider & Model + Mesin | Sebagian: kunci lokal otomatis, status tampil. Kelola kunci belum |
| combos | Provider & Model | Sebagian: daftar combo tampil otomatis. Buat/ubah combo belum |
| quota, usage, settings/pricing | — | Belum ada layar |
| token-saver, proxy-pools, console-log | Mesin (log) | Sebagian: log proses ada. Hemat token dan proxy belum |
| profile, settings | Pengaturan | Sebagian: password terkelola otomatis. Pengaturan 9Router lain belum |
| media-providers | — | Belum ada layar |
| translator, skills, pxpipe | — | Belum ada layar |
| cli-tools | Terminal | Sebagian: alat CLI jalan di Terminal Ubuntu. Layar pengaturannya belum |
| mitm | — | Belum; kemungkinan butuh root, belum terbukti di HP |
| tunnel | — | Belum; membuka 9Router ke internet bertentangan aturan port lokal, perlu keputusan Arif |
| oauth (54 rute) | — | Belum; login langganan lewat router pihak ketiga berisiko ketentuan layanan |
| v1/v1beta (chat, embeddings, images, audio, videos, search) | Chat + Terminal | API jalan di localhost; layar khusus media belum |
| mcp, headroom, tags, version, health | Mesin (status) | Sebagian: status dan versi tampil |

## Urutan layar berikutnya

Mengikuti rencana v3 tahap 2–6: provider (tambah/detail/OAuth),
endpoint dan kunci, combo, kuota/pemakaian/harga, hemat
token/proxy/log, profil, media, translator/skills/pxpipe, cli-tools.
Tiap layar: commit, push, CI hijau, uji di HP Arif. Syarat tahap 0
tetap: satu model gratis menjawab lewat 9Router di Redmi 12C sebelum
chat diganti dari Fire Engine ke Hermes + 9Router.
