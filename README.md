# RouteBridge

Platformă de dispecerat pentru firme cu flotă proprie. Consolidează livrările, verifică destinațiile, calculează și publică rutele, colectează rezultatele curierilor și ține registrul de ramburs. Dispeceratul și PWA-ul folosesc interfețe în română și rusă.

## Pornește demonstrația locală

Rulează din rădăcina proiectului în PowerShell.

```powershell
Copy-Item .env.example .env
docker compose up -d --build
docker compose ps
```

Deschide [RouteBridge local](http://127.0.0.1:4173). Alege **Dispecer** în ecranul de login. Datele sintetice încarcă 19 livrări, 3 vehicule și 3 ture pentru ziua curentă din Chișinău. Alege **Planifică rutele**, pornește calculul și publică. Alege contul **Curier 1**, **Curier 2** sau **Curier 3** pentru a descărca ruta acelui curier, a confirma încărcarea și a raporta o oprire.

Conturile demonstrative au domeniul `demo.routebridge.local`. Folosesc parola demonstrativă `RouteBridge!Demo2026`. Într-un mediu cu date de client setează `RB_DEMO=false` și credențiale proprii înainte de inițializarea unei baze noi.

### Configurare locală fără Docker

Folosește Java 21, Maven 3.9, PostgreSQL 17 cu PostGIS, Python 3.13 și Node.js 24. Configurează un utilizator PostgreSQL și o bază goală. API-ul rulează implicit pe `127.0.0.1:8080`, iar workerul pe `127.0.0.1:8090`.

Folosește câte un terminal pentru fiecare serviciu.

1. Instalează dependențele solverului Python de referință și pornește-l pentru dezvoltare fără Docker. Compose pornește solverul nativ C++.

   ```powershell
   py -3.13 -m venv .venv
   .\.venv\Scripts\python.exe -m pip install -r optimizer/requirements.txt
   $env:RB_OPTIMIZER_TOKEN='routebridge-local-demo-token'
   .\.venv\Scripts\python.exe optimizer/server.py
   ```

2. Configurează baza locală și pornește API-ul. Pentru HTTP local setează explicit cookie-ul fără Secure.

   ```powershell
   $env:RB_DB_URL='jdbc:postgresql://127.0.0.1:5432/routebridge'
   $env:RB_DB_USER='routebridge'
   $env:RB_DB_PASSWORD='<parola locală PostgreSQL>'
   $env:RB_COOKIE_SECURE='false'
   $env:RB_DEMO='true'
   $env:RB_OPTIMIZER_TOKEN='routebridge-local-demo-token'
   mvn -f backend/pom.xml spring-boot:run
   ```

3. Construiește și servește PWA-ul. Buildul de producție activează service workerul necesar pentru redeschiderea fără rețea.

   ```powershell
   Set-Location web
   npm ci
   $env:VITE_DEMO_LOGIN='true'
   npm run build
   npm exec vite preview -- --host 127.0.0.1 --port 4173
   ```

`npm run dev` oferă reîncărcare rapidă la dezvoltare. Pentru testele offline folosește buildul de mai sus.

## Flux operațional

1. Din **Echipă**, invită curierii și ceilalți membri. După acceptare, poți adăuga depozitul, vehiculele și turele în **Flotă și ture**. [Înrolarea echipei](docs/operare.md#echipa-și-înrolarea-curierilor)
2. Alege un fișier CSV UTF-8/XLSX ori o conexiune CRM/API. Fișierele folosesc un ID stabil per comandă și o cheie per livrare. Raportul fiecărui lot arată toate rândurile procesate și clasificările.
3. Confirmă pinurile în coada de verificare. Un pin confirmat se păstrează la reimportul aceleiași adrese. O schimbare a adresei din sursă cere o nouă confirmare.
4. Calculează rutele. Poți fixa o livrare pe o tură și poți modifica ordinea sau repartizarea propusă. Serverul verifică din nou constrângerile înainte de publicare.
5. Curierul deschide PWA-ul online pentru a descărca ruta. Pentru o oprire activă poate deschide pinul confirmat în **Waze** sau **Google Maps**. Confirmările, fotografiile și semnăturile se pot salva pe telefon offline. La reconectare, PWA sincronizează rezultatul și apoi trimite dovada aferentă. [Dovezi de livrare](docs/operare.md#dovezi-de-livrare) · [Itinerarul de rezervă](docs/operare.md#itinerarul-de-rezervă-pentru-curier)
6. Dispecerul urmărește descărcarea, acceptarea și execuția, înregistrează retururile fizice și închide ruta. Financiarul vede rambursul, predarea, corecțiile și exportul CSV. Costul estimat și datele măsurate sunt afișate distinct.

Vezi [fișierul CSV sintetic](fixtures/livrari-pilot.csv) și [depunerea unui lot prin API](fixtures/import-batch.json). Data din fixturi este 3 decembrie 2026. Schimb-o dacă vrei să efectuezi importul într-o altă zi.

## Configurarea unui pilot cu date proprii

În **Setări firmă**, proprietarul sau administratorul configurează fusul orar, limba implicită și regulile de publicare. [Configurația firmei](docs/operare.md#configurația-firmei-și-publicarea-rutelor)

În **Importă livrări**, echipa poate salva și reutiliza maparea pentru fișierele recurente. [Șabloane CSV și XLSX](docs/operare.md#șabloane-pentru-fișiere-recurente)

Proprietarul poate descărca datele operaționale și configura retenția importurilor eșuate din **Setări firmă**. [Export și retenție](docs/operare.md#exportul-datelor-și-retenția-importurilor)

În **Rapoarte**, rolurile administrative și financiare văd perioada abonamentului și consumul. Operatorul activează perioadele după facturare din terminalul de operare. [Abonamente și consum](docs/operare.md#abonamente-și-consum)

În aceeași secțiune, proprietarul, administratorul și dispecerul văd cotele de import, geocodare și calcul și când se resetează. [Limite tehnice](docs/operare.md#limite-tehnice)

În **Rapoarte → Simulare combustibil**, echipa poate calcula un scenariu de economie lunară pornind de la distanța parcursă, consum, prețul combustibilului și abonament. Valorile apar doar în simularea din browser.

| Setare | Utilizare |
| --- | --- |
| `RB_BOOTSTRAP_EMAIL`, `RB_BOOTSTRAP_PASSWORD`, `RB_BOOTSTRAP_COMPANY` | Creează pe o bază nouă compania și contul proprietar. Păstrează parola într-un secret de runtime. |
| `RB_CREDENTIAL_KEY` | Cheie AES de 32 de octeți în Base64 pentru credențiale CRM recuperabile. Salvează cheia separat de backupul bazei. |
| `RB_CRM_HOSTS` | Listă de domenii CRM aprobate, separate prin virgulă. Numai domenii explicite, HTTPS și destinații publice. |
| `RB_OSRM_URL`, `RB_ROUTING_VERSION` | Serviciul rutier privat și identificatorul versiunii datelor. Cu ambele configurate, și demo-ul calculează pe rețeaua OSRM. Configurația demo fără OSRM folosește un traseu schematic. |
| `RB_OSRM_PROFILE`, `RB_OSRM_EXCLUDE_CLASSES` | Profilul pus la dispoziție de instanța OSRM și clasele de drum pe care profilul le acceptă ca excluderi. Matricea și geometria folosesc aceeași configurare. |
| `RB_SERVICE_AREA_GEOJSON`, `RB_EXCLUDED_GEOJSON` | Geometrii GeoJSON Polygon/MultiPolygon cu zonele servite/excluse. Verifică pe infrastructura pilotului datele de frontieră și profilul rutier. |
| `RB_GEOCODER_URL` | Serviciu propriu/contractual compatibil cu endpointul Nominatim Search. Candidații structurați necesită confirmare. |
| `VITE_MAP_STYLE_URL` | Stil MapLibre servit prin HTTPS sau din aceeași origine. Configurarea implicită a demo-ului folosește harta locală. |
| `RB_PROOF_DIR` | Director privat montat pentru dovezi. În Compose se folosește un volum separat. |
| `RB_COOKIE_SECURE` | `true` când serviciul este expus prin HTTPS. |
| `RB_CRM_POLL_MINUTES` | Frecvența de pornire a scanărilor CRM, implicit 5 minute. |
| `RB_CRM_STALE_MINUTES` | Prag de avertizare pentru surse învechite, implicit 20 de minute și cel puțin două intervale de polling. |
| `RB_MONITORING_TOKEN` | Secret opțional pentru colectarea metricilor prin API-ul privat. Configurarea colectorului este în [ghidul de operare](docs/operare.md#sincronizare-și-alerte). |
| `RB_REQUIRE_ADMIN_MFA`, `RB_MFA_KEY` | Activează obligația MFA pentru proprietari și administratori și configurează cheia separată de 32 de octeți în Base64. Înrolarea și recuperarea sunt în [ghidul de operare](docs/operare.md#autentificarea-administratorilor-în-doi-pași). |

În **Conexiuni → Conectează o sursă → Bitrix24**, alege Classic pentru tranzacții sau REST 3.0 pentru tranzacții, lead-uri ori un Smart Process cu etape. Introdu webhookul de intrare în format `utilizator/secret` și domeniul aprobat separat. Pentru amoCRM API v4 poți folosi codul din integrare sau tokenurile existente. Conexiunea arată calea secretă de callback o singură dată. Activează maparea după previzualizarea exemplelor și a etapelor. Pentru scriere, selectează un câmp logistic dedicat și verifică drepturile în portal. [Configurarea Bitrix24](docs/operare.md#conectarea-unui-portal-bitrix24) · [Autorizarea amoCRM](https://www.amocrm.ru/developers/content/oauth/step-by-step)

Pentru un cont `subdomeniu.kommo.com`, alege **Kommo** în **Conexiuni** și aprobă domeniul exact în `RB_CRM_HOSTS`. Profilul `kommo-lead-v4` verifică ID-ul și subdomeniul contului. Acceptă codul OAuth sau tokenul existent, inclusiv tokenul unei integrări private. [Configurarea Kommo](docs/operare.md#conectarea-unui-cont-kommo)

Extensia Manifest V3 se încarcă din directorul `extension/` prin **Load unpacked** în Chrome sau Edge. Citește la cerere rândurile afișate ale unui tabel HTML, verifică dacă tabelul s-a schimbat și poate pregăti lotul direct pentru dialogul de import din RouteBridge. Importul folosește sesiunea web, previzualizarea și confirmarea operatorului. Exportul CSV rămâne disponibil. [Importul din extensie](docs/operare.md#importul-asistat-din-extensie)

[Configurația agentului și contractul 1C](integrations/onec/README.md) · [Conectorul HTTP/JSON universal](docs/integrari-http-json.md)

[Staging și promovarea imaginilor](docs/operare.md#staging-și-producție) · [Calificarea unui portal CRM și a geocoderului](docs/operare.md#calificarea-pilotului)

[Compatibilitatea surselor și probele de calificare](docs/operare.md#sincronizare-și-alerte) · [Testarea mapării CRM](docs/operare.md#testarea-și-activarea-mapării-crm) · [Acces de suport și incidente](docs/operare.md#acces-de-suport-și-răspuns-la-incidente)

## Verificări

```powershell
mvn -f backend/pom.xml verify
npm --prefix web run build
.\.venv\Scripts\python.exe -m unittest discover -s optimizer -p 'test_*.py'
node --test extension/contract.test.mjs
$env:RB_TEST_BASE='http://127.0.0.1:4173'
.\.venv\Scripts\python.exe -m unittest discover -s tests -p 'test_*.py' -v
```

Testele HTTP creează înregistrări într-o **bază demonstrativă izolată**. Cu `RB_SECOND_OWNER` și `RB_SECOND_PASSWORD` verifică suplimentar accesul dintre firme. Benchmarkul sintetic se rulează cu `.\.venv\Scripts\python.exe optimizer/benchmark.py`.

CI rulează testele de recuperare CRM pe o bază PostgreSQL/PostGIS izolată. Pentru a le rula local, setează `RB_CRM_INTEGRATION_DB` la URL-ul JDBC al unei baze de test, configurează `RB_DB_USER`, `RB_DB_PASSWORD`, `RB_MIGRATION_USER` și `RB_MIGRATION_PASSWORD` și rulează `mvn -f backend/pom.xml -Dtest=CrmRecoveryTest test`. Testele aplică migrațiile și creează firme sintetice. Sincronizarea, tranzacțiile și coada rulează local, cu răspunsuri simulate la limita de transport CRM.

CI încarcă [datele sintetice pentru monitorizarea CRM](tests/source-health-fixture.sql) cu un al doilea proprietar de test. Rulează verificarea colectorului dintr-o rețea de test cu `RB_TEST_METRICS_BASE` setat la API-ul privat și cu același `RB_MONITORING_TOKEN` folosit de API.

[Raport de livrare](docs/raport-livrare.md) · [Plan de operare și recuperare](docs/operare.md) · [Sistem de design](DESIGN.md) · [API OpenAPI](contracts/openapi.yaml) · [Contract solver](contracts/solver-request.schema.json)

## Datele hărții demonstrative

Hărțile demonstrative din `web/public/map/chisinau.geojson` și `web/public/map/access-chisinau.webp` folosesc extrasul Moldova furnizat de Geofabrik, cu date © OpenStreetMap contributors și licență ODbL. Traseul desenat pe ecranul de acces este ilustrativ. Valorile matricei din demonstrație sunt date sintetice separate. [Geofabrik Moldova](https://download.geofabrik.de/europe/moldova.html) · [OpenStreetMap și ODbL](https://www.openstreetmap.org/copyright)

