# Open Camera S21FE

Eine modifizierte Version der quelloffenen Kamera-App **Open Camera** von Mark Harman,
angepasst für das **Samsung Galaxy S21 FE 5G** — mit besonderem Fokus auf einen
**lebensschonenden, präzisen Fokus** und **filmische Fokuswerkzeuge**.

> Basiert auf Open Camera (© Mark Harman), lizenziert unter der **GNU GPL v3**.
> Originalquelle: <https://sourceforge.net/p/opencamera/code/> · <https://opencamera.org.uk/>
> Diese modifizierte Fassung steht ebenfalls unter der GPL v3 (siehe `gpl-3.0.txt`).

---

## Warum dieser Fork?

Open Cameras Fokussteuerung fährt den Fokuswert **sofort und sprunghaft** an: Beim Ziehen
des manuellen Fokusreglers wird bei *jedem* Regler-Tick die Linse hart auf den neuen Wert
gesetzt (`CameraController2` schreibt `LENS_FOCUS_DISTANCE` und sendet die Repeating-Request
unmittelbar). Das belastet den Voice-Coil-Fokusantrieb unnötig (Überschwingen, Oszillieren,
Brummen) und erschwert das exakte Treffen einer Tiefe.

Dieser Fork ersetzt das durch eine **gedämpfte, gerampte Fokusfahrt** und ergänzt gezielte
Hilfen für den manuellen Fokus sowie einen filmischen Fokus-Workflow.

## Änderungen gegenüber dem Original

| Bereich | Änderung |
|---|---|
| **Fokus-Dämpfung** | Neue Klasse `preview/FocusDamper.java`: rampt die Fokusdistanz mit begrenzter Slew-Rate sanft zum Zielwert, statt sofort zu springen. Schont den Autofokus-Antrieb und macht das Scharfstellen präziser. Einstellbar unter *Einstellungen → Fotoeinstellungen → Focus smoothing*. |
| **Filmischer Fokus (Cine-AF)** | A/B-**Rack-Focus**: zwei Fokuspunkte speichern und per Tastendruck mit wählbarer Geschwindigkeit sauber von A nach B ziehen (klassischer Focus-Pull). Im On-Screen-Menü, wenn *Cinematic focus tools* aktiviert ist und der manuelle Fokus läuft. Geschwindigkeit: *Focus pull speed*. |
| **JPG-Kompression im Menü** | JPEG-Qualität direkt im On-Screen-Menü (Schnellwahl 50–100 %), zusätzlich zur bestehenden Einstellung. |
| **Focus Peaking** | Neue einstellbare **Empfindlichkeit** (niedrig/mittel/hoch) unter *Einstellungen → Vorschau*. |
| **Lupe/Zoom-Assist** | Nutzt Open Cameras vorhandene „Focus assist"-Funktion (Vorschau zoomt beim Fokussieren), unter *Einstellungen → Vorschau → Focus assist*. |
| **Mehrere Kameras & native Auflösungen** | Open Camera erkennt und durchschaltet bereits **alle** vom System bereitgestellten Kameras (Multi-Cam-Button, standardmäßig an) und bietet die **nativen** Auflösungen je Kamera. Ob das S21 FE Ultraweit-/Teleobjektiv als eigene Kamera-ID freigibt, hängt von der Firmware ab. |
| **Eigene App-ID** | `net.sourceforge.opencamera.s21fe` + Label „Open Camera S21FE", damit die App **neben** dem Original installiert werden kann. |

Alle Änderungen sind im Code mit `S21FE` kommentiert.

## APK herunterladen / installieren

1. Unter **Actions → Build APK** den letzten erfolgreichen Lauf öffnen und das Artifact
   `OpenCamera-S21FE-debug-apk` herunterladen (oder ein getaggtes Release unter **Releases**).
2. Die APK ist **debug-signiert** und direkt per Sideload installierbar
   (Installation aus unbekannten Quellen erlauben).
3. Auf dem S21 FE installieren und testen.

> Hinweis: Es handelt sich um eine Debug-Signatur. Ist bereits das originale Open Camera
> installiert, verhindert die eigene App-ID (`…​.s21fe`) einen Konflikt — beide laufen parallel.

## Selbst bauen

Erfordert JDK 17 und das Android SDK (compileSdk 36). Mit dem mitgelieferten Gradle-Wrapper:

```bash
./gradlew assembleDebug
# Ergebnis: app/build/outputs/apk/debug/app-debug.apk
```

Die GitHub-Action `/.github/workflows/build.yml` baut die APK automatisch bei jedem Push.

## Lizenz

GNU General Public License v3 (oder später). Siehe `gpl-3.0.txt`.
Open Camera ist ein eingetragenes Werk von Mark Harman; dieser Fork respektiert dessen Lizenz
und Urheberschaft.
