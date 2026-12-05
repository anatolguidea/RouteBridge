# Plan de lansare în producție pentru RouteBridge

RouteBridge are deja un flux funcțional de pilot tehnic, de la import la publicare, execuție offline și reconcilierea rambursului. Prima lansare propusă este un pilot asistat pentru o firmă din Moldova cu flotă proprie, un depozit, 2–10 vehicule, cel mult 200 de opriri într-un plan zilnic și interfață în română și rusă. Pornește cu Bitrix24 Classic și CSV/XLSX. Califică amoCRM pe cont real înainte de a-l oferi comercial. [Discuția de produs](https://chatgpt.com/share/6b12c84d-de68-83eb-a6b8-cb7c6c829885) · [Raport de livrare](raport-livrare.md)

Specificația `RouteBridge_Plan_tehnic_complet.docx`, conversația partajată și codul definesc limitele pilotului. Scenariile T01–T24 și epicele RB-01–RB-17 se aplică funcțiilor lansate. Documentul tratează 1C, Kommo, conectorul REST general, aplicația nativă și funcțiile logistice suplimentare ca extinderi cu calificare separată. [Trasabilitatea scenariilor](raport-livrare.md#trasabilitatea-scenariilor-din-document)

## Deciziile de produs

- **Compatibilitate pe profil de integrare.** Adaptoarele introduc comenzi într-un model logistic comun. Un profil confirmă tipul obiectului CRM, drepturile de acces, maparea, cazurile testate și acoperirea. Comanda comercială, livrarea, oprirea și tentativa își păstrează identitățile distincte. Extensia Manifest V3 este o cale de import asistat pentru tabele vizibile, cu acoperire explicită. [Contracte și integrare](../README.md#configurarea-unui-pilot-cu-date-proprii)
- **Sursa comercială și execuția fizică.** CRM-ul controlează comanda și anularea, RouteBridge controlează planul și pinul confirmat, curierul raportează tentativa, iar financiarul verifică încasarea. O anulare după încărcare intră în fluxul de excepții și retur. Scrierea în CRM folosește un câmp logistic aprobat și o coadă persistentă. [Ghid de operare](operare.md)
- **Geografie în trei straturi.** Geocoderul propune un pin cu proveniență, OSRM și OR-Tools calculează planul, iar Waze sau Google Maps deschide următoarea destinație de pe telefon. Prima versiune folosește date rutiere versionate și estimări de durată. Traficul live necesită propria sursă. [Motorul rutier](operare.md#pregătirea-motorului-rutier) · [Waze Deep Links](https://developers.google.com/waze/deeplinks) · [Google Maps URLs](https://developers.google.com/maps/documentation/urls/get-started)

## Situația de la care a pornit planul

| Zonă | Situația înainte de această intervenție | Probă de lansare |
| --- | --- | --- |
| GitHub Actions | La `424d395`, jobul de securitate, Java cu PostgreSQL, buildul web, solverul, contractele, extensia și pornirea Compose au trecut. Prima verificare HTTP a eșuat imediat cu `curl: option --quiet: is unknown`. Testele HTTP, izolarea metricilor și MFA din pașii următori au fost sărite. | Corectează cele trei comenzi `curl`. O rulare completă verde pe configurația livrată. |
| Import și CRM | CSV/XLSX, API, mapare versionată, polling, inbox, reconciliere și outbox. Regresiile CRM exercită baza de date cu transportul simulat. | Inventar de ID-uri, notificări, anulări, drepturi, cote, refresh și automatizări pe portalurile autorizate. |
| Planificare | OSRM, OR-Tools, validator independent, publicare atomică și revizie înainte de încărcare. Benchmarkul sintetic a alocat 200 de opriri pe 10 vehicule în aproximativ 5 secunde de solver, cu matrice pregătită. | Timp complet de la pornire la propunere și fezabilitate pe adrese și drumuri reale. |
| Teren și financiar | PWA, cozi offline, dovezi, retururi și verificare ramburs. Raportul include probe Chromium și date sintetice. | O tură completă pe iPhone și Android, de la descărcare până la reconciliere și închidere. |
| Operare | Compose, migrații Flyway, metrici, reguli Prometheus și utilitar pentru backup logic criptat cu dovezi. | Staging HTTPS, alertă primită de operator și restaurare măsurată a bazei împreună cu dovezile. |

[Rularea CI inițială](https://github.com/anatolguidea/RouteBridge/actions/runs/47340050149) · [Workflow](../.github/workflows/ci.yml#L69) · [Verificările proiectului](raport-livrare.md#verificări-executate)

### Probele din 5 decembrie 2026

- CI a trecut cu verificările HTTP, izolarea metricilor și MFA după corectarea comenzilor `curl`. Workflow-ul include acum și regresia offline în WebKit. Configurația Compose de release a fost validată, iar toate cele 32 de migrații au rulat în mediul local de test. [CI după corecție](https://github.com/anatolguidea/RouteBridge/actions/runs/47521429509) · [Rularea cu proba WebKit](https://github.com/anatolguidea/RouteBridge/actions/runs/47522292354) · [Configurația de release](../compose.release.yml)
- 38 de teste Java trecute pe PostgreSQL 18.7 cu PostGIS, cu transport CRM simulat. Scenariul Java care cere un outbox restaurat configurat separat a fost omis. Au trecut 29 de scenarii HTTP, inclusiv izolarea firmelor și a importurilor din extensie, testul de înrolare și recuperare MFA, testele solverului, contractelor și unitățile de backup.
- Extensia a trecut în Chromium verificarea unui antet modificat după previzualizare, refuzul transferului în fila sursă, transferul în dialogul autentificat și importul în PostgreSQL. Proba a folosit un grant de host exclusiv în pachetul de test pentru a automatiza fila activă în modul headless. Manifestul livrat cere `activeTab`, `scripting` și `storage`.
- Probele de curier au trecut în Chromium și WebKit la dimensiuni de telefon. Cu traficul HTTP oprit, PWA a salvat rezultatul, fotografia și rambursul. După reîncărcare și reconectare, serverul a înregistrat o singură tentativă, dovadă și încasare. Aplicația salvează octeții fotografiei în IndexedDB pentru compatibilitate și poate citi dovezile existente. Verificarea pe dispozitive fizice rămâne în pilot. [Proba WebKit și Chromium](../tests/pwa-offline-browser.mjs)
- Pe OSRM 26.9.0 cu graful auto OpenStreetMap/Geofabrik al Moldovei din 4 decembrie 2026, propunerile sintetice au fost fezabile și publicate la toate cele trei dimensiuni. Datele de livrare au fost sintetice, iar timpii sunt probe individuale. [Extrasul geografic](https://download.geofabrik.de/europe/moldova.html)

| Opriri | Vehicule | Propunere completă | Matrice | Solver |
| ---: | ---: | ---: | ---: | ---: |
| 50 | 2 | 15,68 s | 95 ms | 15,00 s |
| 100 | 5 | 20,70 s | 191 ms | 20,00 s |
| 200 | 10 | 30,85 s | 629 ms | 30,01 s |

Backupul logic semnat și criptat a restaurat un mediu izolat cu 2 firme, 277 de livrări, 21 de rute, 2 dovezi și inventarul cozilor identic cu manifestul. API-ul a servit dovezile cu amprentele originale și a refuzat accesul din cealaltă firmă. Într-un exercițiu separat, PITR a redat tranzacția din WAL până la punctul ales și a exclus tranzacția ulterioară. Obiectivele RPO și RTO se măsoară cu baza și dovezile la volumul clientului. [Procedura de recuperare](operare.md#copii-și-restaurare)

În staging, repetă benchmarkul pentru p95, califică Bitrix24 cu o selecție autorizată și măsoară geocodarea pe cele 500 de adrese de referință. Confirmă amoCRM în proba finală pe contul real, de la autorizare la recitirea rezultatului scris în câmpul logistic aprobat. [Procedura de calificare](operare.md#calificarea-pilotului)

## Ordinea de implementare

### 1. CI complet și staging reproductibil

Înlocuiește `--quiet` cu `--silent` în cele trei apeluri `curl`, păstrând `--quiet` la `docker compose config`. Adaugă `--show-error` la probele de sănătate și urmărește prima rulare completă până la rezultatul testelor HTTP și MFA. Păstrează rapoartele care identifică commitul, imaginea construită, migrația aplicată și scenariile efectiv executate. [Workflow CI](../.github/workflows/ci.yml#L69)

Construiește staging cu configurație proprie, TLS, `RB_DEMO=false`, cookie-uri Secure, `RB_REQUIRE_ADMIN_MFA=true` și secrete distincte. Promovează aceleași imagini testate către producție. Păstrează PostgreSQL, solverul, OSRM și metricile în rețeaua privată. Rulează migrațiile cu rol dedicat, repetă actualizarea pe o copie de test și testează pornirea fără credențiale de migrare în procesul API. Configurează Prometheus și Alertmanager pentru cozi, sincronizare, API, planificare și vechimea copiilor. Provoacă o alertă de test și confirmă cine o primește și ce acțiune urmează. [Configurație Compose](../compose.yml) · [Sincronizare și alerte](operare.md#sincronizare-și-alerte)

### 2. Primul CRM și calitatea adreselor

Califică un portal Bitrix24 Classic cu tranzacții și un fișier al clientului pilot. Compară toate ID-urile accesibile din selecția de test cu raportul RouteBridge. Verifică `eligibilă`, `anulată`, `ignorată` și `inaccesibilă`, inclusiv o schimbare apărută în timpul scanării. Repetă importul, simulează lipsa unei notificări, expirarea tokenului, limitarea API și căderea în mijlocul paginării. Începe cu citire. Activează scrierea într-un câmp logistic după ce verifici permisiunile, recitirea valorii și efectul asupra automatizărilor portalului. Repetă calificarea pe lead-uri și contacte pentru amoCRM. [Testarea mapării](operare.md#testarea-și-activarea-mapării-crm)

Construiește un set autorizat de minimum 500 de adrese confirmate din Chișinău, suburbii, orașe și sate. Include adrese românești și rusești, numere cu sufix și localități omonime. Raportează separat localitatea, strada, numărul de imobil, intrarea, potrivirile ambigue, lipsa rezultatului și timpul de răspuns. Compară istoricul de pinuri din firmă cu o instanță Nominatim proprie sau cu un furnizor contractual. Adaugă registrul de adrese al Moldovei după confirmarea accesului automat și a drepturilor de reutilizare, dacă testul arată acoperire suplimentară. Confirmă pinul înainte de publicare. [Eșantionul propus în discuție](https://chatgpt.com/share/6b12c84d-de68-83eb-a6b8-cb7c6c829885) · [Revizia adreselor](revizie-navigare-securitate.md) · [Politica Nominatim public](https://operations.osmfoundation.org/policies/nominatim/)

### 3. Rutare și o tură completă pe telefon

Rulează OSRM pe un extras Moldova versionat și testează 50, 100 și 200 de opriri, cu cache rece și cald. Include sensuri unice, acces dificil, segmente indisponibile, restricții pe aria deservită, greutate, ferestre, pauze și întoarcere la depozit. Măsoară separat validarea, coada, matricea, solverul și geometria. Testează două publicări concurente, ediția unei livrări după calcul, revizia înainte de încărcare și returul după încărcare. Repetă cu date noi care apar în timp ce dispecerul verifică propunerea. [Pregătirea OSRM](operare.md#pregătirea-motorului-rutier) · [Scenariile T11–T21](raport-livrare.md#trasabilitatea-scenariilor-din-document)

Pe PWA instalată din Safari iOS și Chrome Android, descarcă și acceptă o rută, înregistrează începutul unei opriri, salvează rezultatul, dovada și rambursul offline, închide și redeschide aplicația, apoi sincronizează. Repetă cu actualizarea service workerului, sesiune expirată, reautentificare, rută revizuită, spațiu insuficient și conexiune care cade în timpul uploadului. Verifică starea după revenire, reluarea uploadului și unicitatea evenimentelor și a încasării. Testează deschiderea pinului în ambele aplicații de navigare și itinerarul HTML de rezervă, inclusiv cum se verifică versiunea cu dispecerul. [Execuție offline și itinerar](operare.md#itinerarul-de-rezervă-pentru-curier) · [Dovezi de livrare](operare.md#dovezi-de-livrare)

### 4. Restaurare, confidențialitate și trecere în producție

Configurează arhivarea continuă WAL și backup de bază PostgreSQL. Asigură recuperarea coerentă a dovezilor prin stocare privată cu versiuni sau snapshoturi și un punct de restaurare comun cu baza. Păstrează cheile de recuperare separat. În staging, restaurează pe o destinație izolată, reaplică eliminările de dovezi, verifică accesul pe două firme și reconciliază cozile înainte de a reconecta CRM. Măsoară timpul și ultima tranzacție recuperată pentru datele operaționale și dovezi. Stabilește cu firma retenția, exportul și ștergerea datelor, apoi verifică regulile în configurația lansată. [Procedura de recuperare](operare.md#copii-și-restaurare) · [PostgreSQL PITR](https://www.postgresql.org/docs/17/continuous-archiving.html)

Fă o probă de actualizare și revenire pentru imagini și migrații. Oprește publicările afectate în caz de incident care pune în pericol integritatea, păstrează confirmările curierilor și pregătește continuarea prin itinerar și reconciliere cu dispecerul. Activează prima firmă gradual, cu o zi de planificare în paralel și un subset de rute, apoi extinde la întreaga flotă pilot după închiderea primului ciclu. [Răspuns la incidente](operare.md#acces-de-suport-și-răspuns-la-incidente)

## Impeccable pentru interfața de producție

Modul **Operate** din proiect prioritizează deciziile dispecerului și următoarea oprire a curierului. Am folosit `context`, `shot` și `detect` pentru verificare și ghidurile `harden`, `clarify`, `adapt` și `polish` pentru corecții. Mesajele de salvare offline folosesc aceeași terminologie, iar numărul de rezultate și momentul actualizării sursă rămân lizibile în rusă la 320 px. Scanarea statică finală cu `impeccable detect --json --changed` a raportat zero constatări. Tabelul păstrează probele de repetat pe dispozitive și date de pilot. [Contextul de design](../.impeccable/surfaces/routebridge.md) · [Sistemul de design](../DESIGN.md) · [Impeccable](https://github.com/pbakaus/impeccable)

| Comandă | Țintă și rezultat |
| --- | --- |
| `/impeccable audit` | Parcurge importul, harta, publicarea, curierul și rambursul. Verifică tastatura, focusul, cititorul de ecran, stările, contrastul și comportamentul la zoom 200%. Ținta propusă este WCAG 2.2 AA pentru fluxurile critice. |
| `/impeccable harden` | Verifică date incomplete, sursă CRM învechită, `429`, refuz de acces, conexiune pierdută, conflicte, formulare concurente, cozi și revenire după eroare. Arată când acțiunea este posibilă din nou. |
| `/impeccable clarify` | Uniformizează terminologia RO/RU pentru „salvat local”, „sincronizat”, „necesită reconciliere” și „ramburs verificat”. Corectează numărul și pluralul la import și mapare. Aliniază README și ghidul de operare pentru captarea offline și trimiterea online a dovezilor. |
| `/impeccable adapt` | Verifică 320–430 px la curier și lățimi de laptop și desktop la dispecer. În dialogurile CRM înguste, păstrează lizibile valoarea sursă și rezultatul normalizat. Verifică tastatura mobilă, revenirea din Waze și echivalența între hartă și listă. |
| `/impeccable onboard` | Probează prima invitație, înrolarea MFA, conectarea CRM, testarea mapării, importul și descărcarea primei rute. Administratorul are o acțiune clară după fiecare pas. |
| `/impeccable optimize` | Profilează încărcarea hărții și a propunerii cu 200 de opriri, pe laptop și pe un telefon modest. Măsoară timpul de interacțiune, încărcarea resurselor și latența la schimbarea rutei, apoi retestează după corecții. |
| `/impeccable polish` | La final, aliniază dialogurile, tabelele, unitățile MDL și kg, stările de buton, spațierea și marcajele hartă–listă. Repetă fluxurile de la intrare la rezultat în ambele limbi. |

Folosește `impeccable shot` pentru capturi desktop și mobil cu aceleași date și `impeccable detect --json --changed` după corecții, dacă detectorul automat e inactiv. Rezervă `/impeccable critique` pentru o problemă de ierarhie care persistă după testarea cu utilizatorul. [Comenzile Impeccable](https://github.com/pbakaus/impeccable) · [Ghidul pentru polish](https://github.com/pbakaus/impeccable/blob/main/skill/reference/polish.md) · [WCAG 2.2](https://www.w3.org/TR/WCAG22/)

## Criterii de lansare

| Domeniu | Criteriu de acceptare |
| --- | --- |
| Import și CRM | Toate înregistrările accesibile din setul verificat au rezultat explicabil. Zero duplicate, anulări omise sau actualizări în câmpuri neaprobate. |
| Planificare | Fiecare oprire obligatorie este alocată o singură dată în planurile publicate, cu pin confirmat și constrângeri validate. Obiectiv de măsurat în staging de cel mult 90 s la p95 pentru 200 de opriri și 10 vehicule, de la acceptarea jobului până la propunere, cu setul și condițiile de test consemnate. |
| Curier și ramburs | Zero evenimente, dovezi acceptate sau încasări pierdute ori dublate în probele controlate. Conflictele și datele locale rămase sunt vizibile și pot fi reconciliate. |
| Disponibilitate și date | Rulare CI completă, MFA, verificări pe două firme, alerte livrate, migrare și revenire repetate. Pentru lansarea comercială, exercițiu la volumul pilotului cu RPO ≤15 minute și RTO ≤4 ore. |
| Pilot | 10 zile operaționale propuse cu o firmă și fără incidente deschise care blochează importul, publicarea sau închiderea de tură. Firma aprobă fluxul, suportul și rezultatul măsurătorilor. |

## Efort, cost și valoare comercială

Buget orientativ de **6–8 săptămâni calendaristice** pentru primul pilot, la aproximativ 30 de ore productive pe săptămână și cu acces timpuriu la portal, date și telefoane. Prima săptămână acoperă CI și staging. În săptămânile 2–4 se califică sursa, adresele, rutarea și PWA-ul, cu evaluarea Impeccable în paralel. Săptămânile 5–6 acoperă exercițiul de restaurare și utilizarea asistată. Rezerva acoperă corecții și retestare. Calificarea celui de-al doilea CRM se dimensionează după verificarea accesului și a profilului real.

Măsoară kilometrii din execuție, minutele până la publicare, punctualitatea împreună cu acoperirea măsurării, livrările reușite și timpul de suport. Compară planul de referință și propunerea pe aceleași livrări, vehicule și ferestre. Pentru economia observată folosește odometrul sau o sursă autorizată și compară zile cu volum și arie similare. Arată separat reducerea costurilor și capacitatea de lucru eliberată. [Măsurători și raportare](operare.md#timpul-de-planificare)

Bugetul real include compute pentru aplicație, bază și OSRM, stocare de dovezi și backup, staging, hărți sau geocodare contractuală, monitorizare, domeniu și ore de suport. Motorul open-source elimină taxa per calcul rutier propriu, iar găzduirea și operarea rămân costuri lunare. Pornește cu abonamentul manual existent. Dimensionează oferta comercială cu volum, cost pe firmă și valoare observată în pilot. [Abonamente și consum](operare.md#abonamente-și-consum) · [Discuția despre costuri](https://chatgpt.com/share/6b12c84d-de68-83eb-a6b8-cb7c6c829885)

Etapa următoare poate include OAuth marketplace, publicarea extensiei cu adaptoare calificate, 1C, Kommo, multi-depozit, aplicația Expo și reoptimizarea după încărcare. Prioritatea fiecăreia depinde de un client și un proces operațional verificat.
