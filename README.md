# SpectraField RF Lab (`v1.0.0-S25`)

**Dual-Spectrum (Wi-Fi 7 `2.4 / 5 / 6 GHz` + `802.11mc` RTT + Bluetooth 5.4 LE) Radio Tomographic Imaging, Pose-Graph SLAM & Thermal-Safe Idle Compute Research Workstation** built for **Android 15 / 16 (Samsung Galaxy S25)**.

## Direct APK Download (Samsung Galaxy S25)

Download **`SpectraField-S25-v1.0.0.apk`** from the [Latest Release](https://github.com/skyrackau/spectrafield-rf-lab/releases/latest):
- **Direct APK URL:** `https://github.com/skyrackau/spectrafield-rf-lab/releases/download/v1.0.0/SpectraField-S25-v1.0.0.apk`
- **SHA-256:** `6983e873e284d5548237cbe6a47743567024f9fa9a4a83ae00327d329b01e311`
- **Signing & Alignment:** APK Signature Scheme `v1 + v2 + v3`, 16 KB ELF & `zipalign -P 16` page-aligned, `targetSdk = 35`.

### Samsung S25 One UI Installation Note
1. Open the downloaded `SpectraField-S25-v1.0.0.apk` on your Galaxy S25.
2. If Samsung **Auto Blocker** (One UI 6.1 / 7 / 8) blocks sideloading unknown apps, temporarily toggle **Settings → Security and privacy → Auto Blocker → Off** during installation (you can turn Auto Blocker right back on after installing), and allow *Install unknown apps* for your browser / My Files.
3. If Google Play Protect prompts *"Unrecognized app developer"* (expected for any newly self-signed research APK), tap **More details → Install anyway**.

## Scientific Reconstruction Pipeline

1. **RF-Inertial Pose-Graph Loop-Closure SLAM:** Detects high-correlation multi-band RF fingerprint revisit loops along walked IMU trajectories (`TYPE_ROTATION_VECTOR` + hardware `TYPE_STEP_DETECTOR` / Weinberg stride estimator + barometric elevation) and solves Gauss-Seidel pose-graph relaxation to remove cumulative heading/stride drift.
2. **Differential-Evolution + Analytical-OLS Emitter MLE:** Jointly estimates physical coordinates $(\hat{x}_k, \hat{y}_k)$, reference power $\hat{P}_0$, path-loss exponent $\hat{\gamma}$, shadow variance $\hat{\sigma}_\psi$, and Hessian 95% confidence radii while fusing `802.11mc` time-of-flight RTT ranges.
3. **Multi-Band FISTA + Total-Variation Radio Tomographic Imaging:** Normalizes excess non-line-of-sight dielectric losses across `6 GHz`, `5 GHz`, and `2.4 GHz / BLE` rays using exact Amanatides-Woo 2D voxel ray traversal to reconstruct structural wall/obstacle attenuation maps (`dB/m`).
4. **Cholesky Matérn-3/2 Gaussian Process Kriging & Shannon Capacity Sweep:** Computes posterior signal mean $\mu(\mathbf{x})$, epistemic uncertainty $\sigma(\mathbf{x})$ (Active Learning target generation), and `160 MHz` Shannon capacity placement sweeps.
5. **Thermal-Safe Overnight Idle Compute:** Uses Android `WorkManager` (`RequiresCharging` + optional `RequiresDeviceIdle`) and `PowerManager` thermal throttling (`> 38.2°C` scales down threads 50%; `> 40.5°C` pauses to cool) to harvest overnight processor cycles safely.
