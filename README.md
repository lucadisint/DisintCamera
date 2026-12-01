# Disint Camera — HDR Pro per Albe, Tramonti e Città di Notte

Fotocamera Android nativa (`Camera2 API` + motore C++17 `arm64-v8a` NEON FP16, 16 KB aligned, API 36) progettata e ottimizzata per **Samsung Galaxy S23 Ultra** e **One UI 8/9**.

## Caratteristiche principali
* **Cattura non compressa `YUV_420_888` 12 MP nativi** → salvataggio finale **JPEG Qualità 100%** in `DCIM/DisintCamera` con EXIF completi.
* **Vero Bracketing AEB manuale (`CONTROL_AE_MODE_OFF`) + `AWB Lock`:**
  * **HDR 3** (Alba/Tramonto: `-2.0 / -0.3 / +1.6 EV`, con protezione alte luci contro l'exposure boost di One UI 9).
  * **HDR 5** (Controluce estremo: 5 esposizioni da `-2.6` a `+2.2 EV`).
  * **NOTTE** (Città di Notte: 5 scatti allineati + Stacking anti-rumore & anti-ghosting).
  * **PRO** (Singolo Max-JPG 100% con controllo EV manuale).
* **Motore C++ Nativo (`libdisint_hdr.so`):** allineamento **MTB piramidale a 5 livelli** a mano libera + **Mertens Exposure Fusion** (Piramide Laplaciana a 6 livelli, zero aloni) + micro-dettaglio adattivo anti-rumore + controllo calore tramonto.
* **Mirino Pro:** Livella orizzonte giroscopica, Griglia terzi, Istogramma live + spia alte luci bruciate, Slider EV, Tap-to-Focus, Blocco AE/WB, Autoscatto `0 / 2 / 5s` e Obiettivi `0.6× / 1× / 3× / 10×`.
