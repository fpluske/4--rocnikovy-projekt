# Orbit Quest Management

Prototyp webové aplikace pro správu Meta Quest headsetů. Obsahuje FastAPI backend,
React frontend a SQLite databázi uloženou v persistentním Docker volume.

## Spuštění

Požadavky:

- Docker
- Docker Compose v2

### Spuštění předpřipravených GitHub Packages image

Pro spuštění image publikovaných do GitHub Container Registry použijte
samostatný Compose soubor:

```bash
docker compose -f docker-compose.packages.yml pull
docker compose -f docker-compose.packages.yml up -d
```

Tento soubor používá image
`ghcr.io/fpluske/4--rocnikovy-projekt-backend:latest` a
`ghcr.io/fpluske/4--rocnikovy-projekt-frontend:latest`. Pokud jsou balíčky
neveřejné, nejprve se přihlaste do GitHub Container Registry pomocí `docker login ghcr.io`.

Pro lokální sestavení z kódu použijte nadále `docker compose up --build`.

```bash
docker compose up --build
```

Webová aplikace bude dostupná na <http://localhost:8080>, API dokumentace na
<http://localhost:8000/docs> a kontrola dostupnosti backendu na
<http://localhost:8000/api/health>.

Dashboard v hlavičce zobrazuje, jestli je backend dostupný. Stav se ověřuje
při načtení a každých deset sekund; při nedostupnosti zůstává poslední načtený
seznam zařízení zobrazený a indikátor se přepne na „Server odpojen“.

Pro zastavení:

```bash
docker compose down
```

Databáze zůstává v volume `orbit-data`. Pro kompletní reset lokálních dat lze
explicitně použít `docker compose down -v`.

## Databázový model

Backend při startu vytvoří následující tabulky. Prototyp zatím používá
`Base.metadata.create_all`; před produkčním nasazením bude nahrazen Alembic
migracemi.

- **`devices`** – registrované headsety, sériové číslo, model, stav, baterie,
  firmware, IP adresa, aktuální aplikace, seznam nainstalovaných aplikací
  a poslední kontakt.
- **`commands`** – fronta příkazů pro zařízení (`restart`, `shutdown`, `lock`,
  `unlock`, `update`) a jejich životní cyklus
  (`queued` → `sent` → `acknowledged` → `completed` nebo `failed`).
- **`update_packages`** – verze aktualizace, checksum a backendová download URL
  pro APK uložené v persistentním Docker volume.
- **`audit_events`** – neměnitelný základ auditní historie registrací, příkazů
  a pozdějších heartbeatů.
- **`pairing_requests`** – krátkodobé discovery žádosti s nonce, hashí PINu,
  expirací a stavem (`pending`, `confirmed`, `expired`, `rejected`).
- **`security_pin_config`** – administrátorský bezpečnostní PIN uložený
  šifrovaně pomocí `AUTH_SECRET`.

Příkaz **Spustit** u uživatelské aplikace odešle její package name agentovi,
který ji otevře pomocí launcher intentu. Příkazy **Uzamknout** a **Odemknout** používají Android Lock Task (kiosk) režim.
V tomto režimu uživatel nemůže opustit agentovou aplikaci ani spouštět jiné
aplikace; uživatelské aplikace se při uzamčení pozastaví a při odemknutí z webové
administrace obnoví. Systémové aplikace zůstávají nedotčené. Pro jeho funkčnost
musí být agent při nasazení provisionován jako Device Owner. Příkaz
**Vypnout** není na běžném Androidu dostupný přes veřejné API.

Vztahy:

```text
devices 1 ─── N commands
devices 1 ─── N audit_events
```

Záměrně nejsou vložena žádná demo data. Zařízení se registruje přes dashboard
nebo později přes autentizovaný Quest agent.

## API prototypu

- `GET /api/health`
- `GET /api/auth/status`
- `GET /api/auth/directory` / `PUT /api/auth/directory` – konfigurace AD/LDAP pro admina
- `GET /api/security-pin` / `PUT /api/security-pin` – stav a nastavení bezpečnostního PINu pro admina
- `POST /api/auth/setup` – pouze do vytvoření prvního admina
- `POST /api/auth/login`
- `POST /api/auth/logout`
- `GET /api/users` / `POST /api/users` / `PATCH /api/users/{user_id}` / `DELETE /api/users/{user_id}` – admin
- `GET /api/devices`
- `GET /api/devices/{device_id}/deregistration-challenge` – krátkodobá šifrovaná výzva pro vlastní odebrání headsetu
- `POST /api/devices/{device_id}/deregister` – ověřené vlastní odebrání headsetu
- `GET /api/updates/latest`
- `POST /api/devices`
- `POST /api/devices/heartbeat`
- `DELETE /api/devices/{device_id}`
- `GET /api/devices/{device_id}/commands`
- `POST /api/devices/{device_id}/commands`
- `GET /api/events`
- `GET /api/pairing`
- `POST /api/pairing/discover`
- `GET /api/pairing/{pairing_id}`
- `GET /api/pairing/{pairing_id}/security-pin` – šifrovaný PIN pro klíč headsetu po potvrzení párování
- `POST /api/pairing/{pairing_id}/confirm`
- `POST /api/pairing/{pairing_id}/reject`
- `WS /api/webrtc/{device_id}` – WebRTC signalizační relay pro živý obraz
- `GET /api/webrtc/config` – ICE/STUN/TURN konfigurace pro WebRTC klienty

Při prvním otevření dashboard vyžádá vytvoření admin účtu (heslo musí mít alespoň
12 znaků). Po vytvoření je setup endpoint uzavřený a další přístupy vyžadují
přihlášení. Session je uložená v HttpOnly cookie a backend kontroluje oprávnění
každého dashboard API požadavku; heartbeat, discovery a WebRTC relay zůstávají
veřejnými transportními endpointy pro Quest agenta. Admin může přidávat a odebírat headsety a spravovat
uživatele; role `user` může headsety ovládat, ale nemůže měnit jejich seznam.
Uživatelé s místním účtem si mohou změnit vlastní heslo; heslo adresářového účtu
spravuje AD/LDAP. První vytvořený admin účet je chráněný proti odstranění.
Administrátor může v sekci **Uživatelé a přihlášení** nastavit LDAP/Active
Directory server, Base DN, filtr (s `{username}`), atribut uživatelského jména
a případný bind účet. Podporuje se `ldaps://` i `ldap://` se StartTLS; TLS
certifikát serveru se ověřuje. Bind heslo se v databázi ukládá šifrovaně.
Tlačítko **Otestovat uložené nastavení** ověří spojení, TLS, bind účet a Base
DN. Volba **Ignorovat chyby TLS certifikátu** vypne ověřování certifikátu také
při běžných přihlášeních; tím lze vystavit hesla odposlechu. Používejte ji
pouze dočasně v izolovaném testovacím prostředí. Pro běžný provoz přidejte
certifikační autoritu LDAP serveru mezi důvěryhodné CA.
Volitelné **DN LDAP skupiny administrátorů** mapuje přímé členství v LDAP
skupině na roli `admin`. Role LDAP uživatele se synchronizuje při každém
přihlášení; po odebrání ze skupiny se změní zpět na `user`. Pokud DN skupiny
není nastaveno, existující role LDAP uživatelů se automaticky nemění.
Adresářový účet se založí při prvním úspěšném přihlášení s rolí podle členství
v admin skupině, případně s rolí `user`, pokud skupina není nastavena.
Administrátor může roli LDAP účtu ručně změnit jen do další synchronizace.
Místní účty zůstávají dostupné. Účet se
stejným jménem jako existující místní účet nelze automaticky převzít
adresářovým účtem.

Pro produkci nastavte `AUTH_SECRET` v prostředí Docker Compose na dlouhou
náhodnou hodnotu, která zůstane stabilní (změna zneplatní relace a znemožní
dešifrovat uložené LDAP heslo i bezpečnostní PIN), a při HTTPS zapněte
`AUTH_COOKIE_SECURE=true`.

Skutečné doručování příkazů agentovi a PostgreSQL jsou navazující kroky.
Připojení k PostgreSQL lze připravit nastavením `DATABASE_URL`;
výchozí hodnota je `sqlite:///./data/orbit.db`.

Administrátor nastavuje v nabídce **Správa → Bezpečnostní PIN** šestimístný
PIN, který je jiný než dočasný čtyřmístný PIN pro potvrzení párování. Server ho
ukládá šifrovaně. Headset při párování předá veřejný RSA klíč; po schválení
stáhne PIN zašifrovaný tímto klíčem, dešifruje ho v Android Keystore a uloží
znovu šifrovaně pomocí AES-GCM. Při heartbeatu se zašifrovaně doručí i nová
hodnota po změně v administraci. Tlačítko **Resetovat připojení** v Orbit Setup
i tlačítko **Reset** v Orbit Agentu vyžádají PIN před smazáním připojení; po
pěti chybných pokusech reset na 15 minut zablokují.
Při místním resetu headset požádá server o odebrání zařízení; selhání této
žádosti nebrání lokálnímu resetu. Odebrání zařízení ve webové administraci se
headset dozví při nejbližším heartbeatu a bez dalšího PINu vymaže párování v
Orbit Agentu i Orbit Setupu.
Vlastní odebrání ověřuje držení soukromého klíče headsetu a vyžaduje HTTPS.
Párování také vyžaduje HTTPS; na nezabezpečené HTTP URL agent PIN nestáhne ani
neodešle veřejný šifrovací klíč.
Headset spárovaný starší verzí agenta může použít tlačítko **Aktivovat
bezpečnostní PIN** (nebo **Obnovit zabezpečené párování**). Agent zobrazí nový
dočasný PIN a admin párování znovu potvrdí; stávající záznam zařízení se zachová.

Při prvním spuštění si aplikace zapamatuje URL backendu a ID párovací žádosti.
Po potvrzení dočasného PINu ve webu stáhne šifrovaný bezpečnostní PIN a uloží
stav jako spárovaný. Při dalších spuštěních se
automaticky připojí k uloženému backendu bez nového párování. Spárovaný Quest
agent posílá heartbeat každých deset sekund a přímo v aplikaci zobrazuje, zda
server odpověděl. Heartbeat obsahuje také seznam všech aplikací nainstalovaných
v headsetu; dashboard ho zobrazí v nabídce **Aplikace** u každého zařízení.
Zařízení je po úspěšném heartbeatu
označeno jako `online`; pokud backend neobdrží heartbeat déle než třicet sekund,
dashboard jej při dalším načtení označí jako `offline`.
Dashboard zobrazuje aktuální verzi Horizon OS a stav čekající systémové
aktualizace nahlášené Device Owner agentem. Zobrazuje také verzi Orbit Agenta a porovnává ji
s nejnovějším záznamem v tabulce `update_packages`. Pokud je novější balíček
dostupný, zobrazí jeho verzi a nabídne aktualizaci. Backend kontroluje nejnovější
GitHub Release každou hodinu (nastavení `GITHUB_UPDATE_INTERVAL_SECONDS`), APK
sám stáhne, ověří GitHub SHA-256 digest a uloží do persistentního volume
`orbit-data` (adresář lze změnit přes `UPDATE_STORAGE_DIR`). Tlačítko se zobrazí
teprve po úspěšném stažení a ověření. Headset pak APK stahuje z backendu,
zobrazuje průběh stahování a instalace, instaluje ho jako Device Owner a po
úspěšné instalaci restartuje. APK musí mít stejný podpis jako již nainstalovaný
Agent a vyšší Android `versionCode`.

Aktualizace se vydává jako GitHub Release v repozitáři nastaveném přes
`GITHUB_REPOSITORY`. APK lze sestavit s verzí a monotónním Android kódem:

```bash
./gradlew :app:assembleRelease \
  -PorbitVersion=0.2.8 -PorbitVersionCode=2
```

Server sám nenahrazuje běžící Docker image; po vydání nové serverové verze
zobrazení upozornění a nasazení image zůstává součástí deploymentu.
Při zhasnutí displeje nebo přechodu headsetu do standby agent posílá stav
`standby`, který dashboard zobrazí jako „režim spánku“. Po probuzení se stav
vrátí na `online`.

## Párovací flow

1. Quest aplikace vyšle discovery zprávu s názvem, sériovým číslem, nonce,
   důkazem čtyřmístného PINu a veřejným RSA klíčem vytvořeným v Android Keystore.
2. Backend vytvoří žádost s expirací pět minut; žádost se zobrazí v dashboardu.
3. Administrátor přepíše PIN z obrazovky headsetu do dashboardu.
4. Backend ověří PIN přes nonce, vytvoří zařízení nebo obnoví jeho šifrovací klíč
   a označí žádost jako potvrzenou.
5. Headset stáhne bezpečnostní PIN zašifrovaný svým veřejným klíčem.

V aktuálním prototypu je discovery dostupné přes `POST /api/pairing/discover`;
UDP broadcast/multicast transport bude napojen později na stejný endpoint.
Před prvním potvrzením párování musí admin nastavit bezpečnostní PIN. Veřejný
klíč headsetu a zašifrovaný PIN chrání přenos PINu; pro ochranu samotného
párovacího spojení a veřejného klíče před útokem typu man-in-the-middle
nasazujte API výhradně za HTTPS reverse proxy.

## Živý obraz headsetu

Dashboard obsahuje u online zařízení tlačítko **Živě**. Prohlížeč naváže
WebRTC spojení přes signalizační WebSocket a Android aplikace po systémovém
potvrzení sdílení obrazovky odešle aktuální obraz headsetu. Tlačítko lze použít
u více zařízení a všechny vybrané přenosy se zobrazí současně v galerii; každý
přenos lze samostatně ukončit nebo otevřít na celou obrazovku. Backend pouze
přeposílá WebRTC SDP a ICE zprávy; obrazová data přes něj neprocházejí.
V seznamu zařízení lze přenosy předem vybrat zaškrtávacími políčky a následně
je spustit jedním tlačítkem; dostupná je také rychlá volba všech online headsetů.
Před použitím živého obrazu musí být headset online a aplikace musí být
spárovaná se stejným backendem.

U online zařízení je také tlačítko **Web → headset**. Po kliknutí prohlížeč
pomocí `getDisplayMedia()` nabídne výběr celé obrazovky, okna nebo karty a
vybraný obraz odešle přes WebRTC do aplikace Orbit na headsetu, kde se zobrazí
jako ploché video. Pokud aplikace Orbit není právě otevřená, agent ji při
požadavku automaticky otevře. Sdílení lze ukončit zavřením dialogu nebo
zastavením zdroje v prohlížeči.

Pro sítě, ve kterých přímé ICE spojení neprojde, nastavte TURN server přes
proměnnou `WEBRTC_ICE_SERVERS`. Hodnota je JSON pole kompatibilní s konfigurací
`RTCPeerConnection`, například:

```text
WEBRTC_ICE_SERVERS=[{"urls":["stun:turn.example.com:3478","turn:turn.example.com:3478?transport=udp","turns:turn.example.com:5349?transport=tcp"],"username":"user","credential":"password"}]
```

Android aplikace i web si tuto konfiguraci načtou z `/api/webrtc/config`.
