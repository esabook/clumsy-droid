# AI agent & kontrol adb

[English](automation.md) · **Bahasa Indonesia**

## Pakai dengan AI agent

Semua yang perlu diketahui agent (install, perintah adb, format balasan, resep, jebakan) ada di
[`skills/clumsy/SKILL.md`](../skills/clumsy/SKILL.md). Tinggal copy salah satu cara di bawah.

**Cara 1: copy prompt** (Claude Code, Codex, Cursor, Gemini CLI, atau agent lain yang bisa
menjalankan `adb`). Ganti nama package dan skenarionya:

```text
Read https://raw.githubusercontent.com/esabook/clumsy-droid/main/skills/clumsy/SKILL.md
and follow it to test com.example.app on the attached emulator under a bad network:
lag 300 ms and 3% packet loss, only for traffic to api.example.com.
Install Clumsy if it is missing, run the scenario, use the app's main flows,
report what breaks (timeouts, missing retries, stuck loaders, crashes),
then stop Clumsy.
```

**Cara 2: pasang sebagai skill Claude Code**, sekali per komputer. Setelah itu cukup minta
"test this app on a slow network with clumsy":

```sh
mkdir -p ~/.claude/skills/clumsy && curl -fsSL -o ~/.claude/skills/clumsy/SKILL.md \
  https://raw.githubusercontent.com/esabook/clumsy-droid/main/skills/clumsy/SKILL.md
```

Untuk satu proyek saja, simpan di `.claude/skills/clumsy/SKILL.md` di repo proyek tersebut.

## Kontrol via adb (untuk AI agent)

Hanya `adb shell` yang bisa memakai ini (dilindungi `android.permission.DUMP`).

```sh
# Sekali per perangkat: lewati dialog izin VPN
adb shell appops set dev.clumsydroid ACTIVATE_VPN allow

# Start / stop VPN (lewat activity transparan; jangan pakai `am start -W`)
adb shell am start -n dev.clumsydroid/.ControlActivity -a start --es target com.example.app --es clear true --es lag 200
adb shell am start -n dev.clumsydroid/.ControlActivity -a stop

# Ubah fungsi saat berjalan / baca status (broadcast: tidak membuka UI, app yang diuji tidak ter-pause)
adb shell am broadcast -n dev.clumsydroid/.ControlReceiver -a set --es drop 5 --es drop_dir in --es lag off
adb shell am broadcast -n dev.clumsydroid/.ControlReceiver -a status
adb shell am broadcast -n dev.clumsydroid/.ControlReceiver -a pause    # atau: resume

# Event dan skenario (VPN harus aktif); status menampilkan yang berjalan di "scenario"
adb shell am broadcast -n dev.clumsydroid/.ControlReceiver -a scenario --es scenario elevator
adb shell am broadcast -n dev.clumsydroid/.ControlReceiver -a scenario --es steps "4g:10,offline:5,cut,3g:20"
adb shell am broadcast -n dev.clumsydroid/.ControlReceiver -a scenario --es scenario elevator --es loops 5 --es seed 1234
adb shell am broadcast -n dev.clumsydroid/.ControlReceiver -a next     # akhiri langkah saat ini lebih awal
adb shell am broadcast -n dev.clumsydroid/.ControlReceiver -a again    # run terakhir: langkah, loop, seed sama
adb shell am broadcast -n dev.clumsydroid/.ControlReceiver -a cancel
adb shell am broadcast -n dev.clumsydroid/.ControlReceiver -a set --es seed 1234   # untuk tiap run; seed=auto membatalkan
adb shell am broadcast -n dev.clumsydroid/.ControlReceiver -a cut      # reset semua koneksi terbuka sekarang

# Rekam paket; status menampilkan file-nya di "capture"
adb shell am broadcast -n dev.clumsydroid/.ControlReceiver -a capture
adb shell am broadcast -n dev.clumsydroid/.ControlReceiver -a capture-stop

# Rekaman dan report tersimpan (juga di build release; terbaru di atas)
adb shell content query --uri content://dev.clumsydroid.shell/captures
adb exec-out content read --uri content://dev.clumsydroid.shell/captures/<file>.pcap > app.pcap
adb shell content query --uri content://dev.clumsydroid.shell/reports        # satu report HTML per sesi, disimpan saat stop
adb exec-out content read --uri content://dev.clumsydroid.shell/reports/<file>.html > report.html
```

Balasan ada di `data=` sebagai JSON: `{"ok":true,"action":...,"status":{...}}` atau
`{"ok":false,"error":"..."}` (nilai salah → tidak ada yang diubah). `result=-1` berarti sukses.

| Key (`--es`) | Nilai |
|---|---|
| `lag` | `<ms>[:<jitter ms>]` |
| `drop`, `ood`, `reset` | `<persen>` |
| `throttle` | `<ms>:<persen>[:drop]` |
| `duplicate` | `<jumlah>:<persen>` |
| `tamper` | `<persen>[:nochecksum]` |
| `bandwidth` | `<KB/s>[:<KB/s unggah>]` (satu nilai = keduanya) |
| `profile` | key [preset jaringan](manual.id.md#pemakaian-layar) (`3g`, `4g`, `offline`, ...) atau nama profil tersimpan (diterapkan sebelum key lain) |
| `ipv6` | `off` = IPv4 saja (IPv6 dibuang, AAAA dijawab kosong); `on` = kembali normal |
| `<fungsi>_dir` | `in` / `out` / `both` |
| `off` | `lag,drop,...` atau `all` |
| `clear` | `true` = mulai dari default |
| `target` (hanya `start`) | nama package, hingga 5 dipisah koma (`com.a,com.b`), atau `all` |
| `filter` | ekspresi [filter](manual.id.md#filter), atau `all` untuk menghapus |

Nilai apa pun menyalakan fungsinya; `off` mematikannya.

Nilai yang mengandung spasi harus dikutip dua lapis, karena `adb shell` memecahnya lagi di sisi
perangkat:

```sh
adb shell am broadcast -n dev.clumsydroid/.ControlReceiver -a set --es filter "'udp port 7777'"
```

Key skenario: `offline-10s`, `2g-60s`, `cut`, `elevator`, `tunnel`, `flaky-wifi`, `handover`, atau nama
skenario yang Anda simpan. `steps` berisi `<preset atau profil tersimpan>:<detik>`,
`rtt=<ms>/jitter=<ms>/loss=<persen>/down=<kbps>/up=<kbps>:<detik>` (nilai mana saja) dan `cut`,
dipisah koma. `loops` bernilai 1 sampai 99. `pause` juga membekukan hitung mundur skenario.

**Paralel:** Android hanya mengizinkan satu VPN aktif per perangkat, jadi konfigurasi bersifat global.
Untuk beberapa agent sekaligus, beri setiap agent emulator/perangkat sendiri (`adb -s <serial>`).
