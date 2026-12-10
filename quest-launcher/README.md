# Orbit Quest pairing app

## Aplikace Agent a Setup

Projekt nyní vytváří dvě APK:

- `app` / `cz.orbit.quest` – Orbit Agent. Je device owner, obsahuje heartbeat,
  vykonávání příkazů, boot receiver a WebRTC foreground service. Nemá launcher
  obrazovku pro běžné používání.
- `setup` / `cz.orbit.setup` – Orbit Setup. Je běžné konfigurační GUI, které
  předává URL backendu a název headsetu agentovi přes chráněný broadcast.

Agentova Activity se otevře pouze při prvním párování nebo při systémovém
potvrzení sdílení obrazovky. Po spárování a při startu headsetu se Agent pokusí
dialog pro sdílení obrazovky otevřít automaticky. Android ale stále vyžaduje
potvrzení uživatelem; po potvrzení převezme sdílení foreground service. Po
dokončení konfigurace může být Setup ukončen, agentové služby na něm nejsou
závislé.

Vývojové debug APK lze sestavit takto:

```bash
./gradlew :app:assembleDebug :setup:assembleDebug
```

Výsledné soubory jsou v `app/build/outputs/apk/debug/` a
`setup/build/outputs/apk/debug/`.

Debug APK nepoužívej na headsetu, který má přijímat OTA aktualizace z GitHub
Releases. Skripty pro instalaci a lokální update níže sestavují Agenta i Setup
jako release APK se stejným podpisovým klíčem. To je nutné také proto, aby
Setup mohl používat podpisové oprávnění Agenta a obě aplikace měly shodné
Android ID.

Minimální Android aplikace pro první spárování headsetu s Orbit backendem.

Aplikace obsahuje `DeviceAdminReceiver`, takže ji lze při provisioningu nastavit
jako device owner. Samotné přidání receiveru nemění oprávnění aplikace; device
owner se nastavuje pouze během úvodního nastavení zařízení nebo podporovaným
enterprise provisioningem.

## Spuštění

Nainstaluj obě APK. Párování se provádí pouze v aplikaci **Orbit Setup**;
agent se po potvrzení PINu nastaví a spustí na pozadí. `Orbit Agent` není potřeba
otevírat pro běžné párování.

V aplikaci Setup nastav URL backendu dostupnou ze stejné sítě jako headset,
například:

```text
http://192.168.1.10:8000
```

`localhost` ani `127.0.0.1` na headsetu neodkazují na počítač s backendem.

Setup zobrazí PIN, čeká na jeho potvrzení ve webovém dashboardu a po potvrzení
uloží připojení do agenta. Tlačítko **Resetovat připojení** zastaví agenta,
smaže uložené připojení a umožní nové párování.

## Device owner provisioning

Pro headset, který bude dostávat OTA aktualizace z GitHub Releases, instaluj
release Agenta tímto skriptem (vyžaduje `.orbit-signing.env`):

```bash
./install-na-headset.sh 0.2.8 2
```

Ruční instalace debug APK níže je určená pouze pro vývoj; debug Agent nelze
aktualizovat release APK s jiným podpisovým klíčem. Setup musí mít stejný
podpis jako Agent.

Pokud už je nainstalovaný debug Setup, release Setup jej nemůže přepsat.
Odinstaluj pouze Setup (`adb uninstall cz.orbit.setup`) a spusť instalační nebo
update skript znovu. Tím se smaže lokální nastavení Setupu a bude potřeba
headset znovu spárovat; Orbit Agent jako Device Owner se neodinstaluje.

Po sestavení debug APK lze ověřit dostupnost admin komponenty:

```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb shell dumpsys package cz.orbit.quest | grep -A 10 -B 5 DeviceAdmin
```

Na čistém, dosud neprovisionovaném zařízení lze aplikaci nastavit jako device
owner:

```bash
adb shell dpm set-device-owner \
  cz.orbit.quest/.OrbitDeviceAdminReceiver
```

Pokud zařízení už dokončilo úvodní nastavení (`device_provisioned=1`), Android
obvykle vyžaduje factory reset nebo enterprise provisioning. Smazání Meta účtu
tento stav samo o sobě nezmění. Stav ownera lze ověřit příkazem:

```bash
adb shell dpm list-owners
```

Aplikace odešle:

```text
POST /api/pairing/discover
```

Po úspěšném odeslání se žádost zobrazí ve webu na `http://localhost:8080`.
Administrátor zadá PIN zobrazený v headsetu a zařízení se spáruje.

Identifikátor zařízení je v tomto prototypu `ANDROID_ID`. Později jej nahradíme
stabilním identifikátorem z Quest/enterprise správy, pokud bude dostupný.

Po potvrzení párování si aplikace uloží URL backendu do lokálního úložiště.
Při dalších spuštěních ji použije automaticky a nové párování nevyžaduje.
Stav připojení se ověřuje heartbeat zprávou každých deset sekund a zobrazuje se
přímo v aplikaci jako připojený nebo odpojený server.
Při zhasnutí displeje agent hlásí backendu stav `standby`; po probuzení jej
změní zpět na `online`.

Po spárování aplikace skryje ovládání nového párování a zobrazí tlačítko
**Reset**. Jeho použitím se uložené spojení smaže, vygeneruje se nové párování
a aplikace se vrátí do párovacího režimu.

## Aktualizace Orbit Agenta

Backend pravidelně kontroluje nejnovější GitHub Release, APK stáhne, ověří
SHA-256 digest a uloží do svého persistentního úložiště. Dashboard nabídne
**Aktualizovat** pouze headsetům se starší verzí. Po kliknutí Agent otevře
obrazovku s průběhem, stáhne APK z backendu, ověří digest, nainstaluje ho přes
`PackageInstaller` a po úspěchu headset restartuje. Release APK musí být
podepsané stejným klíčem jako nainstalovaný Agent a musí mít vyšší
`versionCode`; samotné zvýšení `versionName` pro Android instalaci nestačí.

Pokud je headset online, lze v dashboardu stisknout **Živě**. Aplikace si
vyžádá systémové oprávnění ke sdílení obrazovky a následně obraz odešle přímo
do prohlížeče přes WebRTC. Backend slouží pouze jako signalizační relay.

## Skript pro vydání nové aktualizace

Pro první instalaci Agenta a lokální instalaci nové verze použij release
podpisový klíč z `.orbit-signing.env`:

```bash
./install-na-headset.sh 0.2.8 2
./update-na-headset.sh 0.2.9 3
```

Oba skripty vyžadují `versionName` a kladný Android `versionCode`. Při lokálním
update musí být `versionCode` vyšší než už nainstalovaný. První instalační
skript nastaví Agenta jako device owner a je určený pro nové/neprovisionované
zařízení. Pokud je už na zařízení debug Agent jako device owner, release APK
nelze přes něj bezpečně přepsat kvůli odlišnému podpisu; skript zařízení
automaticky neresetuje.

V adresáři `quest-launcher` lze sestavení, ověření podpisu a vytvoření GitHub
Release provést jedním příkazem:

```bash
cd quest-launcher
./release-update.sh 0.2.9 3 "Popis změn"
```

První argument je `versionName`, druhý vyšší Android `versionCode` a třetí je
volitelný text poznámky k releasu. Skript načte `.orbit-signing.env`, podepsané
APK ověří, vypíše SHA-256 a vytvoří GitHub Release v tagu `v0.2.9`.
