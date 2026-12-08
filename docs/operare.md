# Operarea RouteBridge

## Componente și izolare

Aplicația web și PWA rulează în același domeniu cu API-ul. Serverul verifică rolul și apartenența la firmă, iar DB folosește chei străine compuse cu `tenant_id`. Workerul de optimizare primește intervale, cantități, costuri și matrice. În release, API-ul apelează workerul prin rețeaua internă `optimizer_private`, cu tokenul propriu al solverului. Nginx, baza și proxy-ul TLS folosesc rețeaua lor obișnuită. Secretele de CRM rămân în aplicația server. [Configurația Compose](../compose.release.yml)

## Staging și producție

`RouteBridge release images` construiește imaginile API, solver și web pentru Linux amd64 după ce ultima rulare CI de tip `push` a commitului pe `main` a trecut. CI cere ca atât buildul, cât și verificarea de securitate să se încheie cu succes. Release-ul scanează imaginile locale exacte, pornește configurația de release pe o bază sintetică și verifică migrarea, MFA, importul, metricile și solverul. Proba creează o rută cu o predare semnată, un act și un ramburs, apoi repornește aceleași imagini cu baza și dovezile restaurate într-un proiect Compose separat. Verifică amprentele dovezilor și ale tentativelor cu reviziile de aplicare, izolarea firmei și autentificarea după restaurare. Publicarea verifică digestul de configurație din registry față de imaginea folosită la probe. Introdu URL-ul HTTPS al stilului MapLibre și preia referințele `RB_API_IMAGE`, `RB_OPTIMIZER_IMAGE`, `RB_WEB_IMAGE` cu digest din artefactul rulării. Testează aceste referințe în staging și folosește-le la promovare. [Workflow de release](../.github/workflows/release.yml) · [Proba de recuperare](../tests/verify-release-stack.sh)

În exercițiul de restaurare, o confirmare semnată rămâne în coada telefonului până după repornirea aplicației. Proba verifică acceptarea dovezii cu semnatarul inițial, refuzul datelor schimbate și păstrarea unei singure încasări după retrimitere. [Proba HTTP](../tests/verify_release.py)

CI verifică separat recuperarea scrierilor CRM. Proba creează două baze temporare, restaurează o arhivă semnată în a doua și confirmă o singură scriere către furnizorul simulat. Baza sursă păstrează jobul `PENDING` cu zero încercări. Ambele baze temporare sunt eliminate la încheiere. [Scriptul probei](../tests/verify-crm-outbox-recovery.sh) · [Workflow CI](../.github/workflows/ci.yml)

Pentru rulare locală, folosește o instanță PostgreSQL/PostGIS de test pe `127.0.0.1`. Configurează `RB_DB_USER` și `RB_DB_PASSWORD` pentru un rol care poate crea baze și instala extensia PostGIS în bazele temporare. Scriptul folosește Maven, Java 21, Python 3, GnuPG și utilitarele PostgreSQL din `PATH`. Pentru o altă cale a utilitarelor PostgreSQL, setează `RB_CRM_BACKUP_PG_BIN`. Transmite portul instanței de test în comandă.

```bash
bash tests/verify-crm-outbox-recovery.sh 5432
```

Artefactul `routebridge-functional-evidence` al fiecărei rulări reușite consemnează identificatorii Docker verificați în ambele medii, probele de reluare a sesiunii și de revenire a solverului, integritatea dovezilor, reconcilierea volumului pe două replici, ștergerea după restaurare și durata recuperării sintetice. Include și trecerea de la schema V33 la schema candidatului, aplicația V33 pornită după restaurare și amprenta JAR-ului vechi de test. Este disponibil și când scanarea blochează publicarea. Înainte de publicare, workflow-ul verifică aceste rezultate, compară identificatorii probei cu cei ai buildului și digesturile de configurație cu raportul OSV. Pentru aceeași probă locală, setează `RB_RELEASE_FUNCTIONAL_REPORT` la calea unui fișier nou și `RB_RELEASE_LEGACY_JAR` la JAR-ul compilat din commitul auditat `a34ee5a`. Rulează `bash tests/verify-release-stack.sh`. Dacă JAR-ul lipsește din configurarea locală, rezultatul pentru migrare și revenire apare `null`. [Configurația workflow-ului](../.github/workflows/release.yml)

Pregătește câte un fișier de configurare protejat pentru staging și producție cu variabilele din `compose.release.yml`. Folosește o bază PostgreSQL/PostGIS și un rol de runtime distincte per mediu. Baza folosește codarea `UTF8` pentru normalizarea adreselor și a identificatorilor. Configurează SSL și verificarea certificatului PostgreSQL în URL-ul JDBC conform furnizorului. Administratorul bazei instalează PostGIS și acordă rolului de runtime acces la schemă și la tabelele create de rolul de migrare. Containerul de migrare se încheie înainte de pornirea API-ului. Rolul de runtime rămâne activ în API. [Configurarea de release](../compose.release.yml) · [Modelul de granturi](../infra/init-db.sh)

Folosește domenii HTTPS și porturi loopback distincte. În configurația de exemplu a proxy-ului TLS, setează domeniul, certificatul, cheia și portul mediului. Proxy-ul direcționează traficul către `127.0.0.1:RB_PORT`, înlocuiește `X-Real-IP` cu adresa clientului verificată la intrare și setează `X-Forwarded-Proto` la `https`. Configurează `RB_INGRESS_PROXY_IP` cu adresa exactă din care primește conexiunea containerul web. Proxy-ul aplicației acceptă adresa clientului și schema HTTPS de la acel peer, rescrie `X-Forwarded-For` și elimină celelalte antete de forwarding înainte de API. Limita de autentificări folosește adresa astfel validată. Configurația de exemplu exclude calea de callback și parametrii ei din jurnale. [Configurația proxy-ului TLS](../infra/ingress.nginx.conf.example) · [Modulul Nginx pentru adresele clienților](https://nginx.org/en/docs/http/ngx_http_realip_module.html)

Proba de release pornește configurația proxy-ului TLS pe loopback cu un certificat temporar și verifică redirecționarea HTTP, HSTS, autentificarea cu cookie `Secure` și adresa clientului folosită la limitare. Restul fluxului folosește aceeași origine HTTPS, inclusiv după restaurare. Artefactul funcțional marchează rezultatul în `https_ingress`. În staging, repetă proba cu certificatul, domeniul și proxy-ul instalat acolo. [Proba de release](../tests/verify-release-stack.sh)

Raportul de release include `offline_route_shell`, cu calea, dimensiunea și SHA-256 pentru service worker, desenul rutei și cele două fișiere ale hărții interactive. Proba verifică prin HTTPS că desenul este inclus în pachetul offline și că instalarea service workerului se poate termina înainte de încărcarea hărții interactive. Pe telefoanele pilotului, verifică și redeschiderea aplicației instalate fără semnal după descărcarea unei rute. [Proba HTTPS](../tests/verify_release.py) · [Scenariul din browser](../tests/pwa-offline-browser.mjs)

Configurează URL-urile private pentru OSRM și geocoder, versiunea grafului, domeniile CRM autorizate, secrete distincte pentru MFA și CRM și colectorul Prometheus pe rețeaua internă. Configurația de release dezactivează accesul conturilor și firmelor demo, inclusiv dintr-o bază existentă, cere cookie Secure și activează MFA administrativ. V49 stochează sesiunea, CSRF și starea MFA în PostgreSQL. API-urile cu aceeași bază aplică împreună limitele pe minut și adresă verificată, inclusiv 30 de autentificări, 120 de cereri MFA sau invitații pentru fiecare categorie și 240 de callbackuri. V50 aplică o limită separată de 240 de cereri pe minut pentru tokenul CSRF. Sesiunea anonimă expiră după 10 minute de inactivitate. Autentificarea reușită activează expirarea obișnuită de opt ore de inactivitate. Trecerea de la sesiunile din memorie la V49 cere o autentificare nouă. [Spring Session JDBC](https://docs.spring.io/spring-session/reference/guides/boot-jdbc.html)

Folosește manifestul descărcat din rularea aprobată și aceleași opțiuni Compose la verificare și instalare, inclusiv fișierele de configurare suplimentare. Înainte de pornire, scriptul verifică referințele cu digest, adresa proxy-ului TLS, opțiunile de demo, cookie Secure, MFA și oprirea Flyway în serviciul API. După pornire, `--running` compară identificatorii efectivi ai imaginilor cu cele aprobate și verifică starea migrării, a solverului și a serviciului web. Verifică aceleași setări pe fiecare container API și adresa proxy-ului în containerul web. Cu `--api-replicas 2`, cere exact două replici. Repetă verificarea cu configurația de producție înainte de promovare. [Verificarea manifestului și a containerelor](../infra/verify-release-config.py)

```bash
staging=(--env-file /cale/privata/routebridge-staging.env -f compose.release.yml -p routebridge-staging)
manifest=/cale/privata/routebridge-release.env
python3 infra/verify-release-config.py "$manifest" "${staging[@]}" &&
  docker compose "${staging[@]}" pull &&
  docker compose "${staging[@]}" up -d --no-build --pull never --scale api=2 --wait &&
  python3 infra/verify-release-config.py "$manifest" "${staging[@]}" --running --api-replicas 2
```

Verifică `/actuator/health` prin domeniul public, apoi autentificarea, MFA, importul și o rută de test. Confirmă alerta de probă. Dacă ai folosit variabilele `RB_BOOTSTRAP_*` la prima instalare, șterge-le din configurația protejată după înrolarea proprietarului și recreează containerul API. Execuția depinde de păstrarea volumului privat `proofs`. Include volumul și cheile în exercițiul de restaurare. Păstrează digesturile versiunii precedente și testează compatibilitatea cu migrația înainte de a reveni la ele. [Procedura de recuperare](#copii-și-restaurare)

În Compose, cele două API-uri de pe aceeași gazdă montează același volum privat `proofs` și folosesc aceleași chei. Nginx recitește adresele serviciului `api` din DNS-ul intern Docker. Rulează proba de release în staging și verifică autentificarea, importul și descărcarea dovezilor în timp ce repornești o instanță. Pentru instanțe pe gazde diferite, asigură un volum comun cu operații atomice de redenumire și califică separat topologia. Colectează metricile fiecărei instanțe prin rețeaua privată. [Descoperirea serviciilor în Nginx](https://nginx.org/en/docs/http/ngx_http_upstream_module.html#server)

La un `502` sau `504` generat de proxy, Nginx mai poate face o singură încercare pentru citirile `GET` și `HEAD` ale sesiunii și stării MFA. A doua trecere folosește din nou lista curentă de replici. Răspunsurile aplicației sunt transmise clientului, iar trimiterea parolei și verificarea codului MFA rămân cereri individuale. [Configurația proxy](../infra/nginx.conf) · [Proba de reluare](../tests/verify_proxy_retry.py)

Planurile folosesc o zi și un depozit, cu întoarcere la depozit. Un curier și un vehicul pot avea mai multe curse pe zi, pe ferestre disjuncte. Greutățile sunt în grame, volumele în centimetri cubi, distanțele în metri și duratele în secunde. Costul estimat este exprimat ca sumă în unități minore înmulțite cu 3.000. Plata încasată ține de registrul operațional, cu sume întregi în unități minore.

Coada persistă tipul, tentativa, disponibilitatea, lease-ul și generația revendicării. CRM și optimizarea au lucrători separați de tratarea cererilor. Pentru diagnostic, urmărește stările din Sincronizare și Planificare, identificatorii joburilor și `/actuator/health`. Configurația locală dezactivează jurnalizarea URL-urilor care pot conține secrete de callback.

Solverul rulează câte un calcul într-un proces separat de serviciul HTTP. În timpul calculului, `/health` rămâne disponibil. O cerere concurentă primește `503 OPTIMIZER_BUSY`, iar API-ul replanifică încercarea în coada persistentă. Dacă a găsit deja o propunere validată pentru același plan, API-ul o poate păstra la întreruperea rafinării. Un proces de calcul care depășește timpul alocat și cele opt secunde de toleranță este oprit, iar solverul poate prelua următorul plan.

API-ul poate porni după migrare și cu solverul oprit. Importurile, execuția, dovezile și rambursurile rămân disponibile. Pentru o rută manuală rămân necesare matricea și geometria de la OSRM, precum și validarea pe server. Un calcul automat cu `OPTIMIZER_UNAVAILABLE` așteaptă următoarea încercare în coadă. La revenirea solverului, același job poate continua cât timp mai are încercări. Pentru a trece imediat la planificare manuală pe ziua selectată, apasă **Anulează calculul**, apoi **Formează rutele manual**. Un job trecut în `FAILED` cere un calcul nou din Planificare. [Proba de release](../tests/verify-release-stack.sh)

### Revenirea la versiunea anterioară

Înainte de upgrade, păstrează fișierul Compose al versiunii active, referințele celor trei imagini prin digest, configurația protejată și backupul semnat al bazei și dovezilor. Oprește scrierile API și procesarea CRM, creează copia și menține instalarea în întreținere până trec probele noii versiuni. Înregistrează versiunea din `flyway_schema_history` aferentă arhivei. Păstrează baza migrată pentru diagnostic și reconciliere.

Proba automată pornește de la API-ul V33, apoi migrează baza inițială cu imaginea API de release. Confirmă predarea, semnatarul, fișierele și încasarea în aplicația actualizată și din nou pe copia restaurată cu API-ul V33. În staging, repetă exercițiul cu imaginile instalării active, copia ei și configurația infrastructurii. [Proba automată](../tests/verify-release-upgrade.sh)

Pentru revenire, restaurează copia anterioară într-o bază goală și într-un director privat separat. Folosește imagini și Compose din pachetul anterior. Configurează `RB_DB_URL` cu baza restaurată, un port local separat și cheile care corespund arhivei. În exemplu, `routebridge-recovery` este un proiect Compose nou, iar configurația indică digesturile aprobate ale celor trei imagini. [Restaurarea arhivei](#copii-și-restaurare)

```bash
previous=(--env-file /cale/privata/recovery.env -f /cale/privata/versiunea-anterioara/compose.release.yml -p routebridge-recovery)
docker compose "${previous[@]}" config --quiet
docker compose "${previous[@]}" pull
bash infra/restore-proof-volume.sh /cale/privata/dovezi-restaurate "${previous[@]}"
docker compose "${previous[@]}" up -d --pull never --wait
```

Scriptul transferă dovezile într-un director temporar din volumul de recuperare și publică directoarele firmelor după încheierea transferului. La reluare, acceptă directoarele deja publicate dacă toate fișierele lor coincid cu sursa restaurată și copiază firmele rămase. Păstrează fișierele unui volum care diferă și refuză copierea cât timp există replici API active. Fișierele validate primesc acces privat pentru utilizatorul API `10001:10001`. [Copierea dovezilor](../infra/restore-proof-volume.sh)

Dacă procesul client s-a oprit brusc și containerul `routebridge-restore-…` încă ține blocarea, verifică dacă transferul este activ. Oprește containerul unui transfer abandonat și reia comanda cu același director de dovezi restaurat. În mediul izolat, verifică versiunea schemei, autentificarea, izolarea între firme, dovezile prin API, încasările și coada de integrări. După verificare, redirecționează proxy-ul TLS către portul de recuperare și cere autentificare nouă. [Containere de unică execuție în Compose](https://docs.docker.com/reference/cli/docker/compose/run/)

Dacă noua versiune a primit deja scrieri, reconciliază în mediul izolat modificările apărute după backup. Include predările din telefoane, încasările, operațiile confirmate în CRM, cheile revocate și cererile de retragere a dovezilor. Redeschide accesul după verificarea acestor diferențe.

## Verificări de securitate la livrare

Jobul `security` din GitHub Actions rulează la fiecare actualizare și cerere de integrare. Rulează aceleași verificări local pe Linux sau Windows x86-64 ori pe macOS Apple Silicon, cu Git, Java 21, Maven și Python 3.13 cu pip.

```sh
python infra/security-check.py secrets
python infra/security-check.py dependencies
```

Verificarea de secrete rulează local pe fișierele incluse în depozit și pe istoricul Git disponibil. Valorile detectate sunt mascate. Verificarea dependențelor folosește inventarul Maven, versiunile din `web/package-lock.json` și pachetele rezolvate separat pentru optimizator și teste. OSV primește numai metadate despre numele și versiunile pachetelor. Scriptul verifică SHA-256 pentru executabilele descărcate și returnează o eroare dacă detectează o problemă sau dacă o probă eșuează. [Gitleaks](https://github.com/gitleaks/gitleaks) · [OSV Scanner](https://google.github.io/osv-scanner/)

Buildul imaginilor API, web și solver aplică actualizările disponibile ale distribuției peste imagini de bază fixate prin digest. Fiecare încercare recitește pachetele distribuției cu `--no-cache-filter runtime`. Etapele de compilare și instalare a dependențelor aplicației pot folosi cache-ul BuildKit. Scanarea de release verifică varianta `linux/amd64` a fiecărei imagini. Artefactul `routebridge-runtime-scan-<commit>-<încercare>` conține inventarul, constatările OSV și digestul configurației din arhiva scanată. Înainte de publicare, workflow-ul compară digesturile cu cele înregistrate la build. Release-ul cere pachete de sistem verificabile și eșuează dacă raportul include pachete de sistem pentru care OSV nu poate alege o bază de advisories. O alertă OSV neacoperită, o eroare a scanerului, lipsa variantei cerute sau un digest diferit blochează publicarea. O excepție revizuită intră în `infra/release-osv-exceptions.toml` cu ID-ul avertizării, motivul și `effectiveUntil`, data la care expiră. Fluxul acceptă numai excepții individuale. [Cache-ul etapelor Docker](https://docs.docker.com/reference/cli/docker/buildx/build/#no-cache-filter) · [Scanarea imaginilor cu OSV](https://google.github.io/osv-scanner/usage/scan-image) · [Configurarea excepțiilor OSV](https://google.github.io/osv-scanner/configuration/#ignore-vulnerabilities-by-id)

La actualizarea unei acțiuni din CI sau release, verifică tagul versiunii în depozitul oficial și folosește SHA-ul complet al commitului. Comentariul de lângă referință indică versiunea asociată. [Referința de securitate GitHub](https://docs.github.com/en/actions/reference/security/secure-use)

În fila **Actions**, alege încercarea reușită și descarcă `routebridge-release-<commit>-<încercare>` pentru manifestul de deploy. Rulările de release pentru același commit sunt serializate. Fiecare încercare păstrează separat dovezile de scanare și manifestul pe care l-a produs. [Numărul încercării din GitHub Actions](https://docs.github.com/en/actions/reference/workflows-and-actions/contexts#github-context)

Pentru solverul nativ, scanarea inspectează fișierele ELF din arhiva exactă a imaginii și verifică arhitectura, amprenta și sursa fiecărei biblioteci din `/app`. Registrul `optimizer/native/sources.tsv` fixează commiturile OR-Tools, Protobuf, Abseil, RE2, Eigen și ale celor două biblioteci de protocol. OSV verifică aceste commituri, inclusiv bibliotecile incluse prin antete. Lipsa unei biblioteci din inventar, o amprentă diferită, o interogare incompletă sau o alertă de sursă blochează publicarea.

Indexul `index.json` păstrează pentru fiecare imagine identificatorii de alertă, CVE-urile distincte asociate și versiunile pachetelor instalate. Pentru decizii de remediere, folosește și raportul OSV brut aferent digestului. Un cod de succes însoțit de alerte în raport blochează publicarea în fluxul fără excepții aprobate. [Formatul OSV](https://ossf.github.io/osv-schema/)

Proba funcțională, inclusiv restaurarea, rulează după un build reușit și când scanarea se încheie cu erori sau constatări. Release-ul cere succesul ambelor verificări. Reprodu scanarea cu `python infra/security-check.py images --image-platform linux/amd64 --image-report-dir /cale/rapoarte --image routebridge-api --image routebridge-optimizer --image routebridge-web --native-optimizer-image routebridge-optimizer`. Într-un mediu Linux cu Docker și GnuPG poți reproduce proba funcțională cu `bash tests/verify-release-stack.sh` și cele trei referințe locale în `RB_API_IMAGE`, `RB_OPTIMIZER_IMAGE`, `RB_WEB_IMAGE`. Cheile și arhiva testului sunt temporare și conțin exclusiv date sintetice.

Buildul solverului folosește sursele C++ fixate și verifică amprentele fișierelor externe. CI rulează atât solverul Python de referință, cât și executabilul și serviciul HTTP din containerul nativ. Pentru referința Python, păstrează hashurile pachetelor pentru platformele folosite la dezvoltare. [Buildul nativ](../optimizer/Dockerfile) · [Dependențele referinței Python](../optimizer/requirements.txt)

Pe un mediu Linux ARM64 care emulează `linux/amd64`, pornește proba cu `DOCKER_DEFAULT_PLATFORM=linux/amd64 bash tests/verify-release-stack.sh`. Aceeași platformă trebuie folosită pentru imaginea PostGIS din proba de release.

## Sincronizare și alerte

| Sursă | Configurație verificată local | Probă pentru calificarea la client |
| --- | --- | --- |
| Bitrix24 | Classic pentru tranzacții și REST 3.0 pentru tranzacții, lead-uri și Smart Processes cu etape. Webhook de intrare pentru citire și scriere, notificări autentificate prin tokenul webhookului de ieșire. | Verifică permisiunile, câmpurile și valorile de etapă pe profilul ales. Compară ID-urile după prima scanare. Verifică o anulare și o scriere logistică. Entitățile Sale Orders necesită un adaptor dedicat. |
| amoCRM | API v4, lead-uri și contacte, token autorizat, reînnoire OAuth, notificări asociate contului, citire incrementală opțională și scriere în câmpul logistic mapat. | Verifică fluxul de reînnoire, abonamentul, drepturile, semnalele pentru lead-uri și contacte și regulile declanșate de actualizarea câmpului. Califică filtrarea incrementală separat pe portalul ales. |
| Kommo | Profilul `kommo-lead-v4` pentru lead-uri, relații, articole de catalog, OAuth sau token privat, sincronizare completă și delta. | Verifică drepturile și webhookul pe contul ales. Compară importul și scrierea logistică în același cont. |
| API RouteBridge | Cheie per sursă, loturi cu revizie de comandă, idempotency, anulare explicită și rezultat per element. | Confirmă cheia stabilă de comandă și livrare în aplicația care trimite datele. Testează reluarea aceluiași lot și retrimiterea unei versiuni mai vechi. |
| CSV și XLSX | CSV UTF-8 sau foaie XLSX selectată, mapare confirmată și rezultat per rând. Extensia Chromium poate exporta dintr-un tabel HTML vizibil. | Verifică antetele, formatul datei, unitățile și acoperirea pe fișierele clientului. Pentru extensie, verifică interfața CRM și controlul selecției înainte de instalarea pentru utilizatori. |

### Testarea și activarea mapării CRM

Din **Conexiuni → Configurează**, alege fluxul din lista CRM și setează pentru fiecare etapă efectul **Eligibilă**, **Anulează** sau **Ignoră**. Identificatorii furnizorului sunt afișați alături de denumiri. Dacă schimbi fluxul în formular, alege din nou regulile etapelor. Testul și activarea verifică dacă etapele selectate din catalog există în flux. Dacă furnizorul refuză accesul la listă, poți folosi **Introdu ID-urile manual** și testa maparea pe comenzi cunoscute. [Fluxuri și etape Bitrix24](https://github.com/bitrix24/b24restdocs/blob/main/tutorials/crm/how-to-get-lists/how-to-get-deal-funnels.md) · [Fluxuri și etape amoCRM](https://www.amocrm.ru/developers/content/crm_platform/leads_pipelines)

Alege câmpurile după etichetă și ID. Pentru scrierea rezultatelor, folosește un câmp logistic dedicat și verifică permisiunile înainte de activare. **Opțiuni de test și JSON** permite și editarea directă a mapării.

Butonul **Testează maparea** citește până la 30 de comenzi prin filtrul fluxului. Pentru cazuri cunoscute poți indica până la 12 ID-uri, separate prin spațiu sau virgulă. Compară valorile CRM cu cele normalizate și verifică motivele pentru date respinse ori incomplete. Testul arată valorile implicite pentru fereastră și durata opririi. O dată amoCRM furnizată ca timestamp folosește fusul firmei. Telefonul din contactul asociat, când regula e activă și comanda nu oferă numărul, este verificat în timpul sincronizării. [Filtrarea tranzacțiilor Bitrix24](https://apidocs.bitrix24.com/api-reference/crm/universal/crm-item-list.html) · [Filtrarea lead-urilor amoCRM](https://www.amocrm.ru/developers/content/crm_platform/filters-api)

Testul citește comenzile și validează datele în memorie. În PostgreSQL înregistrează amprentele configurației și contextul testului. Administratorul care a rulat testul are 30 de minute pentru a activa aceeași mapare. O schemă modificată, o reautorizare, o altă versiune activă sau un alt fus al firmei impun retestare. Dacă eșantionul e gol sau omite un caz important, rulează testul din nou cu ID-uri cunoscute înainte de import.

Configurează calea de callback pe domeniul HTTPS al instalației. Pentru Bitrix24, creează webhookul de ieșire pentru tipul de entitate al conexiunii și salvează separat tokenul webhookului în **Conexiuni → Configurează → Notificări CRM**. RouteBridge verifică domeniul portalului, tokenul și tipul de entitate din evenimentele de modificare. Pentru amoCRM, configurează evenimentele lead-urilor și contactelor către calea secretă și păstrează contul autorizat. Rotirea căii o retrage imediat pe cea veche. [Webhookuri Bitrix24](https://apidocs.bitrix24.com/local-integrations/local-webhooks.html) · [Formatul notificărilor amoCRM](https://www.amocrm.ru/developers/content/crm_platform/webhooks-format)

Callbackul primește `202` după salvarea semnalului și a cererii de sincronizare în aceeași tranzacție. Inbox-ul păstrează amprenta și identificatorii relevanți. Programatorul citește cererile persistate și pornește joburile când blocarea firmei este disponibilă. Workerul recitește comenzile indicate, iar schimbările de contact și loturile care depășesc pragul de citire punctuală pornesc o scanare completă. Evenimentele sosite în timpul scanării rămân disponibile pentru următorul job. Dacă sursa încă așteaptă o mapare, semnalele rămân în inbox până la prima sincronizare. Citirile punctuale păstrează separat momentul ultimei scanări complete. Semnalele finalizate expiră după șapte zile.

Sincronizarea salvează fiecare pagină și cursorul ei în aceeași tranzacție. La reluare începe de la următoarea pagină neconfirmată. După a doua scanare, comenzile încă active în RouteBridge și absente din acea scanare sunt recitite individual. O comandă inaccesibilă este semnalată pentru verificare. Pentru amoCRM, poți introduce tokenurile existente sau alege **Cod din integrarea amoCRM** și furniza codul, Client ID, Client secret și Redirect URI înregistrat exact în integrare. Backendul schimbă codul pe perechea de tokenuri, verifică identitatea contului și stochează perechea criptat. La reautorizare verifică același cont. Rotația persistă perechea într-o tranzacție proprie înainte de reluarea cererii. [Documentația amoCRM OAuth](https://www.amocrm.ru/developers/content/oauth/step-by-step)

**Sincronizează** cere o reconciliere completă. Dacă există o citire parțială pentru aceeași conexiune, noul job așteaptă în coadă până la terminarea acelei citiri. Aplicația urmărește apoi jobul complet. Cererile simultane pot urmări aceeași reconciliere, iar retrimiterea unei chei primește același job și după terminare. Raportul complet are domeniul `ACCESSIBLE_RECORDS`. [Contractul sincronizării la cerere](../contracts/openapi.yaml)

Opțiunea **Sincronizează modificările între reconcilieri** activează citirea incrementală pentru amoCRM, Kommo și Bitrix24. După activarea mapării rulează o scanare completă, apoi programatorul citește modificările de la ultimul interval confirmat, cu două minute de suprapunere. După 24 de ore de la ultima reconciliere completă, următoarea scanare reface importul complet. Dacă portalul amoCRM respinge filtrul sau o pagină conține o dată de modificare invalidă ori din afara intervalului, același job reia scanarea completă cu un cursor nou. Dacă accesul la citirea completă este refuzat, conexiunea afișează eroarea de acces. Omiterea unei comenzi din lista de modificări nu declanșează anularea. În amoCRM, disponibilitatea filtrării Alpha se verifică în setările contului, la secțiunea de facturare. [Filtrarea lead-urilor amoCRM](https://www.amocrm.ru/developers/content/crm_platform/filters-api)

Toți workerii instalației folosesc același buget PostgreSQL. Pentru Bitrix24, RouteBridge lasă 750 ms între cererile către același domeniu și suspendă separat metoda unui webhook când furnizorul raportează cel puțin 360 de secunde cumulate. Pentru amoCRM, intervalul minim este de 34 ms pe cont și de 200 ms pe integrație. Credențialele fără `Client ID` folosesc un buget comun cu interval de o secundă. Configurează domeniul canonic al portalului pe fiecare conexiune. [Limitele Bitrix24](https://apidocs.bitrix24.com/limits.html) · [Limitele amoCRM](https://www.amocrm.ru/developers/content/api/recommendations)

La o limitare, jobul revine în coadă cu cursorul păstrat. Așteptarea impusă de bugetul local păstrează încercările disponibile. `QUERY_LIMIT_EXCEEDED` la Bitrix24 suspendă portalul, iar `OPERATION_TIME_LIMIT` suspendă metoda cu webhookul respectiv timp de cinci minute când răspunsul nu include `Retry-After`. Când sincronizarea amoCRM primește `402`, conexiunea trece în starea Abonament expirat și pollingul automat se oprește pentru sursă. După reactivarea accesului, pornește sincronizarea din Conexiuni. [Erorile Bitrix24](https://apidocs.bitrix24.com/settings/performance/limits.html) · [Erorile amoCRM](https://www.amocrm.ru/developers/content/crm_platform/error-codes)

O notificare repetată după începerea sincronizării poate reprezenta o modificare nouă, inclusiv cât timp sincronizarea așteaptă în coadă. RouteBridge păstrează semnalul pentru o recitire după terminarea jobului curent. Pentru un profil amoCRM care citește contactul principal, modifică telefonul direct pe contactul de test și verifică dacă aceeași livrare se actualizează după notificarea de contact.

Rezultatul tentativei de livrare și intenția de scriere se salvează în aceeași tranzacție. Intenția păstrează câmpul aprobat la acel moment. Workerul citește obiectul după ID și confirmă scrierea doar când recitește valoarea așteptată. După o întrerupere, recitirea permite confirmarea unei valori deja aplicate. Un rezultat local mai nou înlocuiește intenția veche, inclusiv când maparea a dezactivat scrierea între timp. O conexiune dezactivată anulează intențiile rămase. [Conversia câmpurilor Bitrix24](https://apidocs.bitrix24.com/api-reference/crm/universal/crm-item-update.html) · [Tranzacțiile amoCRM](https://www.amocrm.ru/developers/content/crm_platform/leads-api)

Cu **Trimite și fazele de livrare**, câmpul logistic urmărește faza curentă din RouteBridge de la publicarea rutei până la rezultatul curierului. Retragerea, returul în depozit și reprogramarea recalculează proiecția. La dezactivarea opțiunii, workerul retrage intențiile de fază rămase în coadă care au fost înregistrate cu V56 sau ulterior. Când o comandă are mai multe expedieri, agregatul folosește faza comună dacă toate coincid. În caz contrar, ordinea de prioritate este `at_stop`, `en_route`, `loaded`, apoi `mixed`. Opțiunea de detalii include faza și custodia fiecărei expedieri separat.

Când JSON-ul cu detalii depășește limita internă de 8.192 unități UTF-16, scrierea păstrează starea calculată pentru comanda întreagă și include cu prioritate expedierea modificată și ultima ei tentativă. Câmpul `truncated` și totalurile `shipments_total` și `history_total` arată că listele pot fi parțiale. Detaliile complete sunt disponibile în RouteBridge. Jurnalul afișează mesajul după recitirea cu succes a câmpului CRM. Limita câmpului real poate depinde de tipul și setările lui pe portal. [Limitele câmpurilor Bitrix24](https://apidocs.bitrix24.com/api-reference/crm/field-length-limits.html)

La următoarea proiecție, câmpul de istoric per expediere folosește ultima tentativă aplicată în RouteBridge. Ora raportată de telefon rămâne în detalii. O reprogramare urmată de o predare acceptată păstrează predarea în rezultat și când telefonul indică o oră anterioară tentativei eșuate. Aceeași regulă se aplică fluxului de rezultate pentru 1C și conectorul HTTP/JSON.

În **Sincronizare**, deschide detaliile scrierii pentru stare, eroare și încercări. Dacă eroarea indică un câmp aprobat schimbat, verifică maparea activă înainte de reluare. Jobul istoric poate folosi numai câmpul din intenția inițială. Instalează V17 cu workerii opriți, astfel încât scrierile vechi să primească destinația din istoricul mapării înainte de reluarea cozii.

### Conectarea unui portal Bitrix24

Adaugă domeniul portalului în `RB_CRM_HOSTS`. În **Conexiuni → Conectează o sursă → Bitrix24**, alege profilul pe care îl suportă portalul. Profilele de tranzacții, lead-uri și Smart Process folosesc un webhook de intrare cu drepturile `crm`. Pentru un Smart Process, introdu `entityTypeId` și activează etapele. Dacă mapezi contacte, companii ori produse, activează legăturile respective în configurarea tipului. RouteBridge verifică metadatele înainte de conectare și reconfirmă câmpurile la import. [Profilurile REST 3.0](https://apidocs.bitrix24.com/api-reference/crm/rest-v3/fields/crm-entity-field-list-rest-v3.html) · [Câmpurile Smart Process](https://apidocs.bitrix24.com/api-reference/crm/rest-v3/items/fields-smart-process.html)

| Profil | Tip | Câmp personalizat pentru rezultat |
| --- | --- | --- |
| `bitrix-deal-classic` | Tranzacție | `ufCrm…` |
| `bitrix-deal-rest-v3` | Tranzacție | `UF_CRM_…` |
| `bitrix-lead-rest-v3` | Lead, fluxul unic `0` | `UF_CRM_…` |
| `bitrix-spa-rest-v3` | Smart Process identificat prin `entityTypeId` | `UF_CRM_…` |
| `bitrix-sale-orders` | Comandă magazin online, fluxul `0` | Import cu acces de citire |

Pentru REST 3.0, importul continuă după ultimul ID citit. Profilul de lead citește catalogul etapelor prin metoda Classic `crm.status.list`, documentată de Bitrix24 pentru acest catalog. Aceeași firmă poate conecta tipuri diferite pe același portal. O tranzacție poate aparține unei singure conexiuni pentru acel portal în aceeași firmă. Conexiunile Classic rămân asociate profilului înregistrat. Într-o instalare cu mai mulți workeri, activează profilele REST 3.0 după actualizarea tuturor workerilor CRM la versiunea compatibilă cu V48. [Citirea obiectelor REST 3.0](https://apidocs.bitrix24.com/api-reference/crm/rest-v3/items/crm-entity-list-rest-v3.html) · [Catalogul etapelor lead](https://apidocs.bitrix24.com/api-reference/crm/status/crm-status-list.html)

Pentru Smart Process, poți folosi evenimentele generale `ONCRMDYNAMICITEMADD`, `ONCRMDYNAMICITEMUPDATE` și `ONCRMDYNAMICITEMDELETE` sau variantele cu sufixul tipului, dacă portalul le oferă. Testează maparea cu ID-uri cunoscute, inclusiv un articol fracționar, un contact asociat și o etapă de anulare. Pentru proiecție folosește un singur câmp logistic de tip text și confirmă prin recitire că valoarea a ajuns pe obiectul corect. [Notificări Smart Process](https://apidocs.bitrix24.com/api-reference/crm/universal/events/index.html) · [Articole REST 3.0](https://apidocs.bitrix24.com/api-reference/crm/rest-v3/product-rows/crm-entity-product-row-list-rest-v3.html)

Pentru **Comenzi magazin online · Sale**, folosește un webhook de intrare cu acces `sale` și permisiunile cerute de portal. Selectează stările eligibile și mapează proprietățile comenzii pentru adresă, dată, destinatar și, dacă e cazul, ramburs. Proprietățile apar cu ID-ul `prop_<id>` pentru a distinge câmpurile care au același nume. Poți mapa `accountNumber` ca număr afișat și activa importul produselor. Rambursul se mapează explicit din proprietatea convenită cu magazinul. [Schema proprietăților](https://apidocs.bitrix24.com/api-reference/sale/property/sale-property-list.html) · [Comenzi](https://apidocs.bitrix24.com/api-reference/sale/order/sale-order-get.html)

Lasă activă opțiunea **Importă fiecare expediere separat** pentru a crea o livrare per ID Bitrix24. Profilul acceptă până la 20 de expedieri pe comandă și verifică alocarea articolelor din coș. Pentru comenzi împărțite, folosește proprietățile expedierii pentru greutate, volum și ramburs. Proprietățile `ship_prop_<id>` apar cu prefixul **Expediere** în formular. Când rambursul este mapat, sursa trebuie să specifice valoarea fiecărei expedieri, inclusiv zero. Poți mapa adresa și destinatarul la nivel de comandă pentru expedieri către același client sau separat la nivel de expediere. Verifică datele pentru fiecare ID din previzualizare. [Alocarea articolelor](https://apidocs.bitrix24.com/api-reference/sale/order/sale-order-get.html) · [Proprietățile expedierii](https://apidocs.bitrix24.com/api-reference/sale/shipment-property-value/sale-shipment-property-value-list.html)

Regula **Comandă anulată în Bitrix24 → Anulează** aplică anularea confirmată tuturor livrărilor comenzii. Flagul de anulare al unei expedieri se aplică doar livrării ei. Când expedierea lipsește din răspuns sau cantitățile sunt incomplete, verifică situația în portal. Poți lega `ONSALEORDERSAVED` la calea HTTPS afișată după configurarea tokenului notificărilor. Citirile automate pot folosi `dateUpdate`, cu revenire periodică la citirea completă. Rezultatele rămân în RouteBridge. Metoda de modificare a proprietăților comenzii scrie colecția întreagă, cu risc de pierdere a actualizărilor făcute în magazin. [Notificarea la salvare](https://apidocs.bitrix24.com/api-reference/sale/events/on-sale-order-saved.html) · [Paginare și filtre](https://apidocs.bitrix24.com/api-reference/sale/order/sale-order-list.html) · [Scrierea proprietăților](https://apidocs.bitrix24.com/api-reference/sale/property-value/index.html)

Modul de import se fixează după prima livrare importată, ca rutele și istoricul să rămână legate de ID-urile existente. Pentru conexiunile V51 care au importat deja în modul pe comandă și primesc ulterior comenzi împărțite, califică fluxul prin HTTP/JSON cu o cheie stabilă pe expediere. La actualizarea la V52, oprește workerii CRM înainte de migrare și pornește-i cu noul API după aplicarea ei.

### Conectarea unui cont Kommo

Adaugă domeniul exact `subdomeniu.kommo.com` în `RB_CRM_HOSTS`. În **Conexiuni → Conectează o sursă → Kommo**, folosește codul OAuth și datele integrării sau un token emis pentru acel cont. La conectare, RouteBridge verifică ID-ul și subdomeniul prin API. La reautorizare păstrează ID-ul conexiunii și verifică ID-ul contului înainte de a înlocui credențialele. [Cont Kommo](https://developers.kommo.com/reference/account-parameters) · [OAuth Kommo](https://developers.kommo.com/reference/get-token) · [Token pentru integrări private](https://developers.kommo.com/docs/long-lived-token)

Testează și activează maparea, apoi pornește prima sincronizare completă. Dacă activezi **Sincronizează modificările între reconcilieri**, citirile automate folosesc intervale de actualizare și revin periodic la scanarea completă. Workerii care folosesc aceeași bază PostgreSQL păstrează cel puțin 170 ms între cererile Kommo. [Filtrele lead-urilor](https://developers.kommo.com/reference/leads-list) · [Limitele Kommo](https://developers.kommo.com/docs/limitations)

În setările Kommo, trimite notificările pentru lead-uri, contacte, companii și articole de catalog la URL-ul HTTPS cu calea secretă afișată de RouteBridge. Calea fixează contul pentru toate citirile. Identitatea contului din semnal, când furnizorul o trimite, trebuie să corespundă conexiunii. Pentru anulare, mapează etapa comercială convenită și verifică recitirea ei. Scrierea rezultatului folosește câmpul logistic dedicat și se confirmă printr-o nouă citire. [Formatul webhookurilor Kommo](https://developers.kommo.com/docs/webhooks-general)

Dispeceratul și Planificarea afișează sursele CRM cu mapare activă care așteaptă sincronizarea, au date învechite sau întâmpină o eroare de acces. Data ultimei sincronizări reușite folosește fusul firmei. Pragul implicit este 20 de minute. Pragul efectiv este cel puțin dublul intervalului de polling pentru a permite următoarea încercare. După o remapare sau reautorizare, sursa așteaptă o sincronizare reușită pentru noua configurație. Planificarea poate continua pe baza livrărilor importate și afișează avertismentul.

Pentru colectare, setează `RB_MONITORING_TOKEN` ca secret aleatoriu din 32–128 de caractere Base64URL. Păstrează valoarea și în fișierul de credențiale montat în Prometheus. Scrape-ul folosește API-ul din rețeaua privată. Proxy-ul web expune numai `/actuator/health`. Metricile de aplicație au etichete de tip job, stare, etapă sau rezultat și agregă numeric toate firmele. [Spring Boot Actuator](https://docs.spring.io/spring-boot/4.1/reference/actuator/endpoints.html)

```yaml
rule_files:
  - prometheus-rules.yml
alerting:
  alertmanagers:
    - static_configs:
        - targets: ["alertmanager:9093"]
scrape_configs:
  - job_name: routebridge
    metrics_path: /actuator/prometheus
    scrape_interval: 30s
    authorization:
      type: Bearer
      credentials_file: /run/secrets/routebridge-monitoring-token
    dns_sd_configs:
      - names: ["api"]
        type: A
        port: 8080
  - job_name: routebridge-backup
    scrape_interval: 30s
    static_configs:
      - targets: ["backup-exporter:9100"]
        labels:
          wal_required: "true"
```

Montează [regulile](../infra/prometheus-rules.yml) lângă configurația colectorului și configurează destinatarul Alertmanager în staging. Adresa `api:8080` este internă rețelei Compose. Indicatorii acoperă disponibilitatea colectării, cozi eligibile și lease-uri expirate, actualitatea CRM, vârsta scrierilor în așteptare, conflictele de execuție primite de server, rate limiting-ul CRM, durata matricei, durata solverului și rezultatele optimizării. Evenimentele care așteaptă încă pe un telefon fără internet devin observabile de server după reconectare. [Configurare Prometheus](https://prometheus.io/docs/prometheus/latest/configuration/configuration/)

Fiecare replică API verifică `/health` al solverului prin rețeaua internă, o dată la 15 secunde. Metrica privată `routebridge_optimizer_reachable` are valoarea `1` după o probă recentă reușită și `0` când proba eșuează sau nu mai există o probă reușită din ultimele 45 de secunde. `RouteBridgeOptimizerUnreachable` avertizează dacă valoarea rămâne `0` timp de două minute și colectorul încă ajunge la replica API. Verifică starea containerului solverului și legătura lui cu replica indicată. Confirmă în staging că destinatarul primește alerta și mesajul de revenire. [Regulile Prometheus](../infra/prometheus-rules.yml)

Pentru 1C și HTTP/JSON universal, `routebridge_source_projections_ready` și `routebridge_source_projections_deferred` numără primele revizii neconfirmate ale comenzilor din sursele active. `routebridge_source_projections_oldest_pending_seconds` măsoară vârsta celei mai vechi dintre acestea, inclusiv în timpul unei amânări. `RouteBridgeSourceProjectionDelayed` avertizează o singură dată pe serviciu dacă vârsta depășește o oră timp de cinci minute. Verifică în jurnalul agentului sau al consumatorului HTTP motivul pentru care prima revizie a comenzii a rămas neconfirmată. [Regulile Prometheus](../infra/prometheus-rules.yml)

Pentru o alertă de coadă, identifică mai întâi tipul de job și verifică ultima încercare în jurnal. Pentru surse CRM, deschide Conexiuni, compară ultima sincronizare cu jurnalul și verifică accesul. După restabilirea sursei, reconcilierea sau reluarea unui job urmează fluxul din Sincronizare.

### Monitorizarea copiilor de siguranță

Pe gazda care verifică arhivele din depozitul de recuperare, pornește `node_exporter` în rețeaua privată cu `--collector.disable-defaults --collector.textfile --collector.textfile.directory=/cale/privata/metrici`. Directorul permite scrierea doar contului care verifică backupul. Folosește în Prometheus adresa acelui exporter în jobul `routebridge-backup`. Pune eticheta `wal_required: "true"` pe mediile care cer recuperare la punct WAL. [Colectorul de fișiere node_exporter](https://github.com/prometheus/node_exporter#textfile-collector)

După preluarea unei arhive din depozit, verificarea semnăturii și a fișierelor publică ora capturii din manifest. Pentru PITR, indică și directorul cu segmentele WAL brute publicate atomic de sistemul de arhivare. Utilitarul verifică numele, dimensiunea și amprenta SHA-256 din manifestul semnat. În caz de eroare păstrează ultima măsurătoare reușită. Pentru backup logic folosește `--metrics-file`. Pentru PITR folosește și `--wal-archive-dir` atât la `create`, cât și la `verify`.

```sh
python infra/backup.py verify --archive "$archive" --signer "$signer" --work-dir "$scratch" \
  --metrics-file /cale/privata/metrici/routebridge-backup.prom --wal-archive-dir "$walArchive"
```

`RouteBridgeBackupMonitoringUnavailable` semnalează lipsa colectării, lipsa măsurătorii sau un ceas cu peste un minut înainte. `RouteBridgeBackupStale` alertează după 26 de ore de la captura verificată, ca prag pentru copia zilnică. `RouteBridgeWalCheckpointStale` alertează dacă punctul WAL verificat lipsește sau are peste 15 minute într-un mediu care îl cere. Confirmarea întregului lanț WAL face parte din exercițiul de recuperare. [Regulile Prometheus](../infra/prometheus-rules.yml) · [Recuperare la un punct WAL](#recuperare-la-un-punct-wal-comun-cu-dovezile)

În staging, configurează destinatarul aprobat în Alertmanager. Folosește un exporter izolat de probă cu `wal_required: "true"` și publică o măsurătoare logică. Confirmă primirea alertei, apoi verifică aceeași copie împreună cu segmentul WAL și confirmă notificarea de revenire. Activează `send_resolved` la destinatarul folosit pentru probă. [Configurarea Alertmanager](https://prometheus.io/docs/alerting/latest/configuration/)

CI verifică regulile cu `promtool test rules tests/prometheus-rules.test.yml` și livrarea către un receptor HTTP local. Pentru aceeași probă locală, pune `node_exporter`, `prometheus` și `alertmanager` într-un director comun și asigură-te că `gpg` și `gpgconf` sunt în `PATH`. Proba generează o arhivă sintetică semnată, respinge segmentul alterat și verifică ambele notificări în receptor.

```sh
RB_BACKUP_ALERT_TOOLS_DIR=/cale/monitorizare python -m unittest discover -s tests -p test_backup_alerting.py -v
```

## Progresul și anularea planificării

În **Planificare**, starea calculului se actualizează pe măsură ce workerul pregătește datele, calculează distanțele și timpii, repartizează opririle și verifică rezultatul. Afișajul distinge așteptarea inițială de o reîncercare și prezintă cauza disponibilă dacă execuția eșuează. Calculele încheiate înainte de V21 apar în istoric fără etapă.

Înainte de calcul, harta arată depozitul și pinurile eligibile. După calcul poți alege **Pinuri**, **Rute** sau **Pinuri și rute**. În vederea combinată, opririle repartizate au numărul din rută, iar cele rămase în plan apar ca pinuri simple.

După publicare, planul rămâne pe ecran. **Deschide execuția** trece la monitorizarea livrărilor. Când revii în **Planificare**, se deschide ultimul plan disponibil pentru ziua aleasă. **Opriri de planificat** revine la pinurile eligibile pentru un calcul nou.

Cu **Formează rutele manual**, repartizează opririle pe ture și ordonează-le. Serverul calculează timpii pe rețeaua rutieră, verifică ferestrele, pauzele, capacitățile și celelalte constrângeri și păstrează ordinea aleasă. Propunerea rezultată folosește aceeași verificare înainte de publicare ca planul automat.

Calculul automat și editorul manual pornesc de la versiunea datelor afișate. Dacă o altă sesiune schimbă selecția, pinurile, flota, depozitele sau setările relevante, interfața actualizează datele și cere verificarea lor înainte de un nou calcul. În editorul manual, repartizarea rămâne vizibilă până când alegi **Revino la datele actualizate**. Formează apoi rutele cu datele curente. [Contractul planificării](../contracts/openapi.yaml)

Calculul automat compară variantele după costul fix al fiecărei ture folosite, distanța rutieră și durata de la încărcare până la revenire. Dacă firma permite omisiuni, penalizarea lor intră în obiectiv și apare separat de costul operațional. Căutarea locală continuă de la cea mai bună repartizare inițială găsită în limita de timp. Pentru ordinea propusă, aplicația păstrează o plecare mai târzie când respectă ferestrele și reduce costul estimat fără a amâna întoarcerea. Verifică valorile per vehicul în **Flotă și ture** pentru ca estimarea să reflecte costurile firmei.

Pentru cel puțin 100 de opriri cu un singur profil rutier și fără perechi de ridicare și predare, solverul poate încerca și metoda Clarke–Wright. Încercarea folosește cel mult 250 ms din bugetul stabilit. Căutarea continuă de la candidatul cu cel mai mic cost dintre repartizările inițiale fezabile. [Strategii OR-Tools](https://developers.google.com/optimization/routing/routing_options)

### Timpul de planificare

Când începi să organizezi livrările, alege ziua în **Planificare** și apasă **Începe măsurarea** înainte de primul calcul. Firma poate avea o măsurare deschisă pentru planul general al zilei și câte una pentru fiecare rută aflată în revizie. Măsurarea pornește la ora serverului, rămâne vizibilă după reîncărcarea paginii și se păstrează între recalculări.

Prima publicare reușită a unei propuneri calculate cu măsurarea activă oprește măsurarea. O propunere calculată mai devreme poate fi publicată și apare ca nemăsurată. **Renunță la măsurare** elimină durata din raport. Propunerile calculate rămân disponibile.

În **Rapoarte → Costuri și execuție**, secțiunea **Timp de planificare** arată începutul, publicarea și durata pentru fiecare plan măsurat al zilei. Media folosește planurile cu măsurători, iar raportul arată separat acoperirea. Exportul JSON al firmei include aceste măsurători.

### Punctualitatea livrărilor

În PWA, oprirea arată fereastra din ruta publicată și regula ei. Pentru o fereastră de început, curierul alege **Începe serviciul** când începe efectiv lucrul la oprire, apoi înregistrează rezultatul. Ambele evenimente se salvează și fără conexiune. Pentru o fereastră de finalizare, raportul folosește ora la care curierul a confirmat **Livrat**.

În **Rapoarte → Costuri și execuție → Punctualitate**, procentul se calculează din livrările măsurate. Raportul arată câte livrări au putut fi măsurate și afișează separat orele lipsă sau inconsistente. Orele declarate cu peste cinci minute înainte de publicare sau după primirea evenimentului sunt tratate ca inconsistente. Începutul raportat după finalizare intră în aceeași categorie. Capetele ferestrei sunt incluse. O schimbare ulterioară din sursă păstrează fereastra din ruta publicată ca reper al măsurării.

Istoricul livrării arată clasificarea și ora folosită. Exportul JSON include fereastra publicată, începutul raportat și clasificarea tentativei. Folosește aceste câmpuri când compari date din perioade diferite.

### Indicatorii pe perioadă

În **Rapoarte → Indicatori pe perioadă**, alege un interval de până la 31 de zile operaționale, cu ambele capete incluse. Raportul pornește cu 14 zile până la ziua selectată. O zi folosită are cel puțin o publicare și o rută pentru care curierul a confirmat încărcarea. Rata de reușită se calculează din tentativele înregistrate, cu numitorul afișat lângă procent.

Costul observat pe livrare folosește costurile înregistrate și livrările reușite din aceleași rute. Distanța observată pe livrare folosește rutele închise cu distanță măsurată. O rută măsurată fără livrări reușite contribuie cu distanța și costul înregistrate și cu zero la numitor. Distanța estimată pe oprire folosește opririle și estimările versiunilor publicate și neretrase. O valoare fără date suficiente apare cu liniuță.

**Descarcă CSV** include câte un rând pentru fiecare zi din interval, inclusiv zilele fără activitate, apoi totalul perioadei. Indicatorii pe perioadă folosesc totalurile și numitorii din întregul interval.

**Anulează calculul** închide jobul activ și înregistrează o singură acțiune de audit. API-ul confirmă și cererile repetate pentru același job pentru care anularea a fost salvată. Un apel către motorul rutier sau către solver aflat deja în curs poate continua până la răspuns. După confirmarea anulării, rezultatul lui este ignorat.

## Date disponibile și verificarea propunerii

**Planificare** afișează totalul opririlor eligibile din ziua aleasă și al turelor disponibile pentru calcul. O tură deja folosită de o rută publicată iese din selecție. Limita unui calcul este de 200 de opriri și 10 ture. La trimiterea cererii, serverul recitește datele și verifică alocările.

**Verificarea planului** arată costul estimat, distanța și durata cumulată. Fiecare rută arată încărcătura din depozit, capacitatea vehiculului, pauza configurată și marfa rămasă după opriri. Pentru un volum incomplet, interfața afișează **Necunoscut**. Pentru ferestrele cu finalizare, intervalul clientului și orele planificate permit verificarea că serviciul se încheie la timp. Penalizarea pentru omisiuni este afișată separat de costul operațional.

Datele de calcul și etichetele capturate rămân asociate propunerii, inclusiv după editarea ordinii. Pentru propunerile istorice, intervalul disponibil arată orele permise de începere, iar adresa este afișată când versiunea livrării încă se potrivește.

## Configurația firmei și publicarea rutelor

Proprietarul și administratorul folosesc **Setări firmă** pentru a alege fusul orar IANA, limba implicită și regulile de publicare. Limba implicită se aplică utilizatorilor care nu și-au ales deja limba în browser. Fusul orar se aplică noilor calcule. O modificare a fusului sau a regulii privind opririle opționale cere recalcularea propunerilor existente. Orele și ziua operațională ale rutelor publicate se citesc în fusul folosit la planificare.

Cu **Permite omiterea opririlor opționale** activată, dispecerul aprobă explicit omisiunile la publicare. Când opțiunea este dezactivată, solverul tratează toate opririle ca obligatorii.

Cu **Cere sincronizare CRM la zi pentru publicare** activată, calculul este disponibil, iar publicarea cere ca toate sursele CRM active cu mapare să fie la zi. După restabilirea sincronizării, propunerea poate fi publicată dacă datele și regulile folosite la calcul sunt încă valabile. Fișierele și sursele API directe nu intră în această verificare.

Pentru fiecare calcul nou, RouteBridge salvează data operațională, depozitul, criteriul selecției și momentul-limită al includerii. Dacă apar livrări eligibile după calcul, **Planificare** afișează câte rămân în așteptare. Dispecerul poate recalcula sau poate bifa **Las în așteptare livrările noi** și publica propunerea. Confirmarea se aplică listei verificate. Dacă între timp componența ei se schimbă, RouteBridge reîncarcă diferențele și cere confirmarea listei actuale înainte de publicare.

**Editează opririle** deschide o versiune precisă a schiței. Dacă între timp se salvează altă versiune, editorul păstrează ordinea pregătită și afișează **Deschide ultima schiță**. Alegerea acțiunii încarcă versiunea curentă și înlocuiește modificările din editor. Dacă s-au schimbat livrările incluse, flota, setările sau graful rutier, recalculează planul. Livrările nou apărute pot rămâne în așteptare și se confirmă separat la publicare. [Contractul editării schiței](../contracts/openapi.yaml)

## Actualizarea ecranului Execuție

**Ultima verificare** arată când serverul a citit împreună rutele și evenimentele de reconciliat pentru ziua selectată. Pentru fiecare rută, ecranul arată separat când a fost primit ultimul eveniment acceptat de la curier. Un rezultat transmis offline păstrează ora la care s-a produs, iar ora de pe ecranul Execuție indică recepția sa în RouteBridge.

În fila vizibilă, aplicația reia citirea la 15 secunde după răspuns. Butonul **Actualizează** pornește o citire la cerere. O cerere fără răspuns expiră după 10 secunde. La o eroare de citire, la pierderea conexiunii sau după 45 de secunde fără o verificare nouă, datele deja afișate sunt marcate ca potențial vechi. Acțiunile de modificare redevin disponibile după o citire reușită.

## Revizia unei rute publicate înainte de încărcare

În **Execuție**, o rută marcată pentru revizie și încă neîncărcată are acțiunea **Pregătește revizia**. Propunerea pornește de la alocările rutei, cu același depozit și aceeași tură. Comenzile anulate, excluse sau mutate în altă zi apar în listă. Adresele marcate **De verificat** se corectează în **Livrări** înainte de calcul.

Ruta rămâne alocată în timpul pregătirii. La **Publică revizia**, dispecerul confirmă că marfa rutei vechi a rămas neîncărcată. Serverul reverifică ruta, opririle, tura și datele sursă, apoi retrage versiunea precedentă și publică alocările noi într-o singură tranzacție. O schimbare survenită între calcul și publicare cere un calcul nou.

Curierul vede versiunea înlocuită și acceptă noua rută. Dacă telefonul a salvat o confirmare de încărcare pentru ruta veche, aceasta rămâne în reconciliere pentru dispecer. Pentru o rută deja încărcată, urmează fluxul de inventar și retur.

## Inventarul din vehicul și returul

După confirmarea încărcării, **Execuție** și **Ruta mea** afișează livrările încă aflate în vehicul și greutatea lor planificată. Curierul poate vedea ultima stare descărcată în timpul unei întreruperi. La reconectare, aplicația recitește inventarul confirmat de server.

O tentativă eșuată, o amânare sau o anulare la sursă păstrează livrarea în inventar până la o confirmare fizică. Când coletul a revenit efectiv, dispecerul alege **Înregistrează retur** pe oprire și introduce motivul. Confirmarea salvează ora și actorul, eliberează alocarea și păstrează tentativa. Reprogramarea unei livrări eligibile poate urma returului. Ruta se poate închide după confirmarea livrărilor și retururilor rămase.

Pentru o rută istorică închisă cu o livrare încă alocată, dispecerul poate consemna returul fizic fără a redeschide ruta. O scoatere istorică fără dovadă de retur este afișată ca neconfirmată. Greutățile istorice provin din snapshoturile păstrate și apar ca necunoscute dacă valoarea originală lipsește.

## Filtre, istoric și corectarea pinurilor

În **Livrări**, filtrele sunt salvate în browser pentru perechea cont–firmă. **Mărime după greutate** arată livrările mici până la prag inclusiv, livrările mari peste prag și livrările fără greutate în opțiunea proprie. Pragul inițial este 30 kg și poate fi modificat. Filtrul se aplică înainte de paginare. **Resetează filtrele** revine la selecția completă. Textul căutării rămâne temporar și se aplică livrărilor de pe pagina curentă.

**Istoric** arată evenimentele înregistrate pentru livrare, în ordinea recepției. **În mașină la curier** apare din confirmarea încărcării rutei, iar **În proces de livrare** apare când curierul alege **Începe serviciul**. Dialogul păstrează și ora raportată de curier atunci când evenimentul o înregistrează. Importurile și modificările din sursă sunt înregistrate în cronologie începând cu V23. Pentru livrările istorice, cronologia folosește evenimentele operaționale deja disponibile și revizia curentă a sursei.

Pentru mai multe adrese, alege **Corectează pinuri în lot** și deschide **Pregătește pinul** pentru fiecare livrare. Alege sau corectează pinul pe hartă, apoi adaugă-l în lot. **Verifică lotul** arată adresele și coordonatele înainte de salvare. Confirmarea aplică până la 20 de pinuri într-o singură tranzacție. Dacă o livrare s-a schimbat, verifică din nou rândul evidențiat sau elimină-l din lot înainte de o nouă confirmare.

Când adresa importată include raionul, geocoderul acordă prioritate candidaților compatibili cu acesta. Un candidat pe care furnizorul îl plasează explicit în alt raion rămâne de verificat chiar dacă are același număr de imobil. Dacă sunt mai multe intrări, alege pe hartă accesul folosit de curier înainte de confirmare.

## Livrări din mai multe surse

Dacă două conexiuni au același ID extern și aceeași cheie de livrare, **Planificare** semnalează verificarea. În **Livrări**, deschide **Posibile suprapuneri între surse** sau acțiunea **Surse** a unei livrări. Dialogul compară identificatorul, adresa, ziua, intervalul, greutatea și rambursul. Mai poți verifica o adresă similară din aceeași zi sau căuta ID-ul extern exact din altă conexiune.

Pentru două comenzi diferite, alege **Sunt livrări distincte**. Le poți revedea cu **Arată și livrările marcate ca distincte**. Dacă este aceeași livrare, confirmă care sursă controlează datele logistice și anularea. Sursa secundară rămâne în registru și continuă să primească actualizările proprii, inclusiv după un reimport. Rezultatele de execuție urmează configurația conexiunii autoritare. Dacă firma așteaptă scriere în CRM, verifică acest rol când confirmi perechea.

Legarea exclude livrarea secundară din planuri și invalidează propunerile care o conțineau. O livrare cu alocare activă, cu marfă încă nereturnată sau cu încercări înregistrate nu poate fi exclusă prin legare. **Separă livrările** desface legătura și aplică din nou regulile proprii fiecărui rând. Deciziile apar în istoricul ambelor livrări.

## Șabloane pentru fișiere recurente

În **Importă livrări**, alege fișierul, verifică separatorul CSV sau foaia XLSX și mapează coloanele. Actualizează previzualizarea, introdu un nume și apasă **Salvează șablonul**. Șablonul păstrează setările de citire și numele coloanelor folosite.

La următorul import, selectează șablonul firmei și previzualizează fișierul. Ordinea coloanelor și a foilor poate varia. Dacă o coloană mapată sau foaia selectată își schimbă numele, aplicația oprește importul. Coloanele suplimentare sunt ignorate. Pentru un format nou, folosește maparea manuală și salvează un șablon nou. Ștergerea unui șablon elimină configurarea reutilizabilă din lista firmei.

## Itinerarul de rezervă pentru curier

Harta apare direct în **Ruta mea**, pentru fiecare rută atribuită. Când telefonul pierde conexiunea, harta afișează traseul și opririle din copia descărcată.

În ecranul **Ruta mea**, **Waze** și **Google Maps** deschid coordonatele opririi active la alegerea curierului. Linkurile transmit doar latitudinea și longitudinea destinației. Furnizorul își stabilește traseul până la oprirea respectivă. Planul și ordinea opririlor rămân în RouteBridge. Disponibilitatea navigației depinde de aplicația furnizorului, conexiune și hărțile disponibile pe telefon. [Waze Deep Links](https://developers.google.com/waze/deeplinks) · [Google Maps URLs](https://developers.google.com/maps/documentation/urls/get-started)

**Ruta pe hartă** desenează traseul publicat și opririle numerotate imediat ce ruta este disponibilă. Harta interactivă se încarcă separat când pornești online. La redeschiderea fără conexiune sau când browserul pierde contextul grafic, aplicația folosește geometria descărcată și un fundal simplu. Acțiunile de livrare sunt disponibile în lista de opriri.

În **Ruta mea → Detalii rută**, alege **Descarcă itinerarul**. Fișierul HTML poate fi deschis sau imprimat după descărcare, inclusiv fără conexiune. Numele fișierului și antetul identifică ziua, ruta și versiunea. Antetul afișează și planul cu revizia folosită la publicare, fusul orar și momentul primirii datelor pe dispozitiv.

Opririle păstrează ordinea din ruta publicată. Pentru opririle de efectuat, copia include adresa, ora estimată, coordonatele și detaliile necesare livrării. Retururile și rezultatele locale au etichete proprii. Expirarea copiei din aplicație cere o nouă descărcare din server înainte de a genera un alt fișier. Un fișier deja salvat rămâne în descărcările dispozitivului. Verifică versiunea cu dispecerul când folosești o copie de rezervă după o modificare de rută.

### Expirarea copiei și sincronizarea rezultatelor

Copia din PWA expiră la zece ore de la ultima citire reușită a rutei de pe server. Aplicația ascunde opririle, închide formularul de rezultat rămas deschis și elimină datele rutei din IndexedDB la expirare sau când browserul îi permite să ruleze din nou. Rezultatele deja salvate pe telefon rămân în coadă.

Ieșirea din cont ascunde ruta și curăță copia locală în browser, inclusiv când există mai multe file deschise. Pentru o ieșire offline, PWA închide sesiunea de server după reconectare, când aplicația poate rula. Curierul care a salvat rezultate offline se autentifică din nou în același cont, selectează aceeași firmă și verifică sincronizarea. Dispecerul tratează eventualele conflicte în **Execuție → Reconciliere**.

## Originea câmpurilor importate

În **Livrări → Detalii → Originea câmpurilor**, alege datele curente sau copia din ruta publicată. Tabelul arată coloana din fișier, calea din JSON, câmpul sau relația CRM și conversiile aplicate. Pentru un import canonic, referința indică poziția în contractul primit de RouteBridge. La articole, `*` indică aceeași regulă pentru câmpul fiecărei linii care îl include.

Revizia afișată aici este revizia valorilor. O anulare ulterioară păstrează originea ultimelor valori importate. Înregistrările vechi devin trasabile după un import care mai poate demonstra acele referințe. Originea câmpurilor rămâne disponibilă proprietarului, administratorului și dispecerului.

## Dovezi de livrare

În **Setări firmă → Dovezi la predare și ridicare**, administratorul poate cere dovezi opționale, confirmare semnată sau confirmare semnată și act. Pentru ridicarea de la expeditor, **Aceeași regulă ca la predare** folosește regula generală. Fiecare oprire primește regula aplicabilă la publicare. Setările noi se văd pe următoarele rute publicate, inclusiv dacă propunerea era deja calculată. La ridicare semnează expeditorul. Pentru returul confirmat la depozit, dovada de predare consemnează persoana care recepționează în depozit.

După **Confirmă încărcarea**, deschide **Dovezi la încărcare → Semnează predarea lotului**. Depozitarul introduce numele și semnează pe telefonul curierului pentru marfa atribuită acelei versiuni a rutei. PWA păstrează semnătura offline și o trimite după acceptarea evenimentului de încărcare. Dispecerul o poate descărca din **Execuție → Dovezi la încărcare** pentru ruta respectivă. O rută cu marfă inițială din depozit acceptă o semnătură la încărcare de maximum 1 MiB, alături de până la patru acte pe lot și actele individuale ale opririlor. Curierul poate continua fluxul și când semnătura depozitarului lipsește.

În PWA, după **Confirmă încărcarea**, deschide **Acte la încărcare → Scanează un act**. La destinație, adaugă actul în **Confirmă livrarea** sau în **Dovezi** după înregistrarea rezultatului. Verifică imaginea, rotește-o și decupează marginile individual dacă este nevoie. **Folosește actul** păstrează imaginea editată. În confirmarea livrării, **Salvează rezultatul** înregistrează împreună rezultatul, semnătura și actul ales.

Editorul funcționează offline. Acceptă JPEG sau PNG de până la 20 MiB și 64 megapixeli. Actele se comprimă pe telefon în JPEG, cu latura lungă de maximum 2.200 px și limita de 5 MiB per fișier. Fotografiile de dovadă folosesc același editor, cu latura lungă de maximum 1.920 px.

După o predare, deschide **Semnează primirea**. Destinatarul introduce prenumele și numele de familie și semnează pe telefon. **Salvează semnătura** păstrează numele și desenul PNG de cel mult 1 MiB ca o singură dovadă. Poți închide dialogul când dovada apare ca salvată pe telefon.

La reconectare, PWA sincronizează mai întâi rezultatul. O dovadă pentru un rezultat acceptat se leagă la tentativă. Dacă rezultatul ajunge la reconciliere, fișierul se leagă la evenimentul respectiv, fără să înregistreze o predare sau o încasare. PWA elimină copia din coada telefonului după confirmarea fișierului de către server. Dacă transferul se întrerupe sau serverul nu răspunde în timpul alocat, dovada rămâne salvată. Poți apăsa **Sincronizează** sau lăsa aplicația deschisă cu acces la rețea pentru reîncercare. Retrimiterea folosește același ID de dovadă.

Pe volumul POSIX din configurația de release, API-ul sincronizează fișierul temporar, îl mută atomic și sincronizează directorul firmei și rădăcina volumului. Confirmarea în baza de date urmează după aceste operații. O eroare de stocare returnează `503 PROOF_STORAGE_UNAVAILABLE`, iar retrimiterea cu același ID poate continua operația. Pentru o instalare nativă, pregătește calea `RB_PROOF_DIR` pe volumul persistent înainte de pornire. Garanția de persistență în producție depinde de volumul montat și de comportamentul lui la sincronizarea fișierelor și directoarelor. [Sincronizarea fișierelor pe Linux](https://man7.org/linux/man-pages/man2/fsync.2.html) · [Operația de stocare](../backend/src/main/java/md/routebridge/ProofStorage.java)

La salvarea unei confirmări noi, telefonul fixează și numele semnatarului. Evenimentul trimite o amprentă calculată cu o valoare aleatorie. Numele și valoarea aleatorie sunt trimise separat la încărcare, iar serverul verifică amprenta înainte de a accepta dovada. Serverul păstrează numele în registrul dovezii, fără valoarea aleatorie. Dacă apare mesajul că datele semnatarului diferă, dovada rămâne pe telefon pentru verificare cu dispecerul. Confirmările salvate înainte de actualizare se pot transmite în formatul lor inițial. [Contractul confirmării](../contracts/openapi.yaml)

CI rulează `tests/pwa-offline-browser.mjs` în WebKit pe o firmă sintetică. Proba verifică planul manual, harta descărcată, actele editate, confirmarea semnată, rezultatul și rambursul. Întrerupe și corpul cererii de încărcare, apoi reține confirmarea unui upload deja salvat la server, pentru a verifica reluarea fără dubluri. Aceeași probă se poate rula în Chromium cu argumentul `chromium`. [Proba de browser](../tests/pwa-offline-browser.mjs)

În **Dovezi salvate pe telefon** poți verifica fișierele rămase, reîncerca trimiterea sau elimina local un fișier cu confirmare. Opțiunea de a descărca o copie scrie fișierul în descărcările dispozitivului. Folosește-o în procedura de recuperare agreată cu firma. Coada este separată pe firmă și cont, persistă după logout și are o limită de 100 de fișiere sau 50 MiB. Sistemul de operare sau browserul poate elimina stocarea aplicației. Un rezultat respins rămâne cu dovada locală pentru verificare.

În **Execuție**, dispecerul poate deschide dovezile la încărcare ale rutei și dovezile opririi sau ale evenimentului din **Evenimente de reconciliat**. Încărcarea pe oprire, tentativa și evenimentul acceptă până la patru dovezi disponibile ori în curs de încărcare. Exportul firmei include rolul semnatarului și legătura cu contextul operațional. Fișierele disponibile sunt păstrate în volum privat și incluse în copia de siguranță.

### Aplicarea unui rezultat la reconciliere

Pentru o ridicare și o predare salvate în aceeași ordine pe telefon, verifică întâi ridicarea dacă ambele rezultate apar în **Evenimente de reconciliat**. Dovada predării poate fi consultată între timp. Aplică predarea și confirmă rambursul după ce ai verificat ridicarea. Istoricul păstrează semnătura expeditorului la ridicare și semnătura destinatarului la predare.

În **Execuție → Evenimente de reconciliat**, consultă dovezile disponibile și alege **Revizuiește**. Dialogul arată oprirea, rezultatul și ora raportate de curier, ora primirii și cauza conflictului. Poți consemna evenimentul, îl poți închide ca duplicat sau îl poți escalada. Un eveniment escaladat poate fi revăzut dacă rezultatul devine verificabil.

Opțiunea **Aplică rezultatul verificat** este disponibilă când aceeași oprire rămâne alocată unei rute deschise și încărcate, coletul se află în custodia curierului și oprirea încă permite înregistrarea tentativei. Bifează verificarea rezultatului și explică observația în audit. Dacă livrarea sau ruta s-a schimbat între citire și salvare, urmează condițiile afișate după reîncărcarea datelor.

Pentru o predare cu ramburs datorat sau declarat, dialogul arată ambele valori și modalitatea declarată, dacă există. Introdu suma verificată, moneda și modalitatea de plată. Introdu 0 după ce ai verificat că nu s-a încasat nimic. Confirmarea înscrie cel mult o tentativă și o singură încasare dacă suma verificată este pozitivă. Istoricul păstrează raportarea curierului, dovezile și confirmarea dispecerului. La următoarea sincronizare, curierul vede rezultatul aplicat. O tentativă eșuată sau amânată păstrează coletul în inventar până la înregistrarea returului.

### Păstrarea și eliminarea dovezilor

În **Setări firmă → Retenția dovezilor de livrare**, proprietarul poate configura între 7 și 3650 de zile de la încărcarea fișierului. Politica automată pornește dezactivată. După activare, aplicația selectează până la 200 de dovezi expirate per firmă la minutul 23 al fiecărei ore UTC. Proprietarul poate previzualiza numărul pentru o durată și confirma eliminarea unui lot conform politicii salvate.

În **Execuție → Dovezi**, proprietarul poate proteja un fișier care trebuie păstrat. Protecția îl exclude din loturi și trebuie ridicată înaintea unei eliminări individuale. Pentru eliminarea individuală, proprietarul alege motivul și confirmă. Accesul și includerea în export încetează imediat. Tentativa și registrul de ramburs rămân în istoric.

Workerul încearcă să ștergă fișierele la 15 secunde. Elimină fișierul activ, temporarele sale și copiile din carantină. Pe volumele POSIX, confirmă ștergerea în registru după sincronizarea directoarelor afectate. Retrimiterea operației sincronizează directoarele inclusiv când fișierele au dispărut la încercarea anterioară. O eroare de volum, de acces sau de sincronizare lasă cererea în coadă, cu reîncercare după cinci minute. Dacă numărul din **Fișiere în așteptarea ștergerii** persistă, verifică montarea volumului privat, permisiunile și mesajele `Proof erasure delayed` din jurnalul serverului. După ștergere rămân identificatorul și auditul operației. [Codul workerului](../backend/src/main/java/md/routebridge/ProofRetention.java)

## Încasarea și verificarea rambursului

La o predare cu ramburs, curierul alege **Numerar**, **Card** sau **Transfer bancar** înainte de a salva rezultatul. Aplicația salvează modalitatea împreună cu suma și rezultatul offline și le sincronizează la reconectare. Încasările istorice fără această informație apar cu modalitatea **Nespecificată**.

În **Rapoarte → Ramburs**, proprietarul sau rolul financiar poate consemna predarea numerarului sau o corecție cu motiv. Pentru card și transfer este disponibilă corecția. Verificarea este accesibilă proprietarului, administratorului, dispecerului și rolului financiar. Compară suma înregistrată și numerarul predat cu documentele disponibile, consemnează ce ai verificat și alege **Confirmă verificarea**. Dacă sumele diferă, rolul financiar înregistrează întâi ajustarea justificată.

Verificarea păstrează sumele, autorul și ora. O predare sau o corecție ulterioară cere verificarea noii versiuni, iar verificarea anterioară rămâne în exportul firmei. O cerere repetată pentru aceeași verificare păstrează identificatorul și rezultatul inițial. CSV-ul include modalitatea de plată și ultima verificare pentru fiecare încasare.

## Exportul datelor și retenția importurilor

Proprietarul descarcă din **Setări firmă → Export de date** un fișier JSON pentru un interval de cel mult 31 de zile, cu ambele date incluse. Exportul include livrările din interval și livrările asociate rutelor din interval. Păstrează seriile și versiunile rutelor, inclusiv cele retrase, plus opririle, tentativele, rambursurile, măsurătorile și metadatele dovezilor. O tentativă confirmată la reconciliere include evenimentul original, confirmarea dispecerului și sumele de la momentul confirmării. Imaginile se descarcă separat din funcția de dovezi. Exportul cuprinde date operaționale ale firmei active. O cerere este limitată la 20.000 de înregistrări și 16 MiB. Dacă se atinge o limită, repetă exportul cu un interval mai scurt.

În **Retenția importurilor eșuate**, proprietarul poate estima câte joburi sunt eligibile și poate salva o durată între 7 și 365 de zile, măsurată de la ultima actualizare a jobului eșuat. Politica pornește dezactivată. După activare, serviciul procesează până la 500 de joburi eligibile per firmă la minutul 17 al fiecărei ore UTC. La pornirea directă a serverului, operatorul poate seta `RB_IMPORT_RETENTION_CRON` pentru un program diferit, tot în UTC. **Elimină acum** permite aplicarea imediată a unui lot, cu confirmare. Jurnalul păstrează identificatorul jobului, codul erorii și amprenta folosită pentru deduplicare. După eliminare, reimportă datele cu o cheie nouă dacă eroarea a fost corectată. Importurile reușite își eliberează deja corpul brut la finalizare.

Exporturile, modificările politicii și loturile de eliminare apar în jurnalul de audit. Durata pentru corpul brut al importurilor eșuate și durata pentru dovezi se aleg independent. Stabilește termenele pentru datele operaționale, audit și copiile de siguranță împreună cu firma. La restaurare, reevaluează pragurile de retenție înainte de reconectarea utilizatorilor și a integrărilor.

## Abonamente și consum

După emiterea facturii, operatorul înregistrează perioada, referința facturii și limitele confirmate cu firma. Folosește UUID-ul firmei din sesiunea RouteBridge și o conexiune PostgreSQL autorizată prin `PGHOST`, `PGPORT`, `PGDATABASE` și `PGUSER`. Contul operatorului citește `tenants`, poate citi și insera în `subscriptions`, poate actualiza `subscriptions.voided_at` și poate insera în `audit_log`. Contul API are nevoie de citire pe `subscriptions`. În producție, păstrează drepturile de scriere pe abonamente la operator și migrații.

```sh
python infra/manage-subscription.py activate --tenant 01234567-89ab-4cde-8123-456789abcdef --plan "Flotă regională" --invoice FACT-123 --operator id-operator --from 2027-01-01 --through 2027-01-31 --vehicles 5 --monthly-deliveries 500
```

Datele de început și de sfârșit sunt incluse și se interpretează în fusul firmei. Reînnoirea se poate înregistra din timp pentru ziua de după expirare. Perioadele suprapuse sunt refuzate. Repetarea aceleiași activări întoarce `UNCHANGED`. Pentru o corecție, anulează înregistrarea cu motiv și înregistrează din nou perioada agreată. Jurnalul păstrează activarea și anularea, operatorul și rolul PostgreSQL al sesiunii.

```sh
python infra/manage-subscription.py void --tenant 01234567-89ab-4cde-8123-456789abcdef --invoice FACT-123 --operator id-operator --reason "Corectarea perioadei de facturare"
```

Proprietarul, administratorul și rolul financiar pot verifica **Abonament și consum** în **Rapoarte**. Cota de livrări se calculează după luna zilei de rută, cu o singură unitate pentru fiecare livrare distinctă publicată în acea lună. O rută publicată poate fi executată și sincronizată după expirare sau anulare. Publicarea de rute noi și activarea vehiculelor cer un abonament valabil pentru firmele trecute pe facturare. Pilotul folosește limitele deja configurate până la prima înregistrare de abonament.

## Limite tehnice

Fiecare firmă are contoare proprii, comune instanțelor API. Proprietarul, administratorul și dispecerul văd consumul și ora resetării în **Rapoarte → Limite tehnice**. Serverul aliniază intervalele la UTC, iar ecranul arată ora în fusul firmei. Toate instanțele API folosesc aceleași valori de configurare.

| Resursă | Plafon implicit | Configurare |
| --- | ---: | --- |
| Rânduri acceptate prin API sau fișiere CSV/XLSX | 30.000 pe oră | `RB_IMPORT_ROWS_PER_HOUR` |
| Previzualizări și confirmări de import din fișier | 60 pe oră | `RB_FILE_PREVIEWS_PER_HOUR` |
| Apeluri către geocoder pentru adrese fără rezultat în cache | 60 pe minut | `RB_GEOCODER_REQUESTS_PER_MINUTE` |
| Calcule noi de rută | 30 la 10 minute | `RB_PLANNING_REQUESTS_PER_10_MINUTES` |

Un calcul acceptă maximum 200 de opriri și 10 ture. Retrimiterea unui lot ori calcul deja acceptat, cu aceeași cheie și aceleași date, restituie jobul existent fără a contoriza din nou rândurile sau calculul. Previzualizările, confirmările și reîncercările din fișier consumă cota de procesare înainte de citirea fișierului. Fiecare instanță API procesează maximum două fișiere simultan. Un apel către geocoder se contabilizează înainte de solicitarea furnizorului, inclusiv dacă furnizorul răspunde cu o eroare. Sincronizările CRM au propriile reguli pentru cotele furnizorilor.

La HTTP `429`, clientul poate citi `Retry-After` și datele `used`, `limit`, `requested` și `reset_at`. Pentru un lot mai mare decât plafonul orar, trimite loturi mai mici. Rutele deja publicate și evenimentele curierilor își continuă fluxul în timpul unei limitări tehnice.

## Autentificarea administratorilor în doi pași

În staging și producție setează `RB_REQUIRE_ADMIN_MFA=true`, `RB_COOKIE_SECURE=true` și o cheie separată `RB_MFA_KEY` de 32 de octeți în Base64. Autentificarea în doi pași se aplică utilizatorilor cu apartenență activă de proprietar sau administrator în oricare dintre firme. Un cont cu factor sau tichet emis păstrează cerința MFA și dacă setarea globală este oprită. Cheia MFA se salvează criptat separat de baza de date și se restaurează împreună cu datele de cont.

Operatorul emite tichetul într-un terminal autorizat către PostgreSQL, cu variabilele de conexiune `PGHOST`, `PGPORT`, `PGDATABASE` și `PGUSER` și cu autentificarea administrată separat. Comanda afișează tichetul la emitere. Transmite-l titularului pe un canal verificat. Contul se autentifică cu parola, introduce tichetul, scanează codul QR cu o aplicație TOTP și confirmă un cod nou. Fereastra implicită a tichetului este de 20 de minute. O autentificare cu parolă permite configurarea sau verificarea codului timp de cinci minute.

```powershell
python infra/issue-mfa-ticket.py administrator@firma.example --operator id-operator --reason onboarding
```

Confirmarea rotește identificatorul sesiunii. Un cod TOTP acceptat se consumă pentru acel cont, inclusiv între sesiuni simultane. După cinci încercări nereușite, contul așteaptă expirarea ferestrei de cinci minute. Pentru recuperarea unui dispozitiv pierdut, verifică titularul și emite un tichet nou cu `--reset` și motivul intervenției. Resetarea revocă factorul vechi și accesul operațional al sesiunilor confirmate anterior. Jurnalul reține emiterea tichetului, resetarea și înrolarea. [RFC 6238](https://www.rfc-editor.org/rfc/rfc6238.html)

Într-o bază de test separată, testul `tests/test_mfa.py` folosește un proprietar sintetic și programul de emitere a tichetelor. Configurează `RB_TEST_MFA_BASE`, `RB_TEST_MFA_PSQL` și variabilele PostgreSQL pentru acea bază. Verifică în staging livrarea tichetului, recuperarea și ora serverului înainte de lansare.

## Echipa și înrolarea curierilor

Proprietarul deschide **Echipă**, alege adresa invitată și rolul, apoi transmite personal linkul afișat la emitere. Invitația este valabilă 48 de ore și se consumă la acceptare. O invitație nouă pentru aceeași adresă și firmă o revocă pe cea anterioară neacceptată.

Titularul unui cont nou își setează parola în formularul de acceptare. Titularul unui cont existent intră cu adresa invitată și finalizează MFA când contul o cere. Acceptarea adaugă firma la același cont. Pentru un membru cu rol de curier, apare automat o fișă de curier în **Flotă și ture**. Curierul cu acces în mai multe firme selectează firma din ecranul **Ruta mea**.

Proprietarul poate schimba rolul sau dezactiva accesul din **Echipă**. Modificarea cere o autentificare nouă pentru firma respectivă și păstrează istoricul membrului. Curierul fără acces activ este exclus din planurile noi. O propunere care depinde de accesul retras trebuie recalculată. Rutele deja publicate rămân vizibile în **Execuție**, unde dispecerul vede avertismentul și poate trata retragerea, returul sau închiderea în funcție de încărcare. Telefonul poate avea date descărcate anterior până la expirarea cache-ului. Pentru un dispozitiv offline, urmează și procedura de reconciliere a evenimentelor locale.

## Pregătirea motorului rutier

Folosește o versiune OSRM fixată, un profil adecvat autoturismelor și un extras Geofabrik verificat. Fluxul MLD execută `osrm-extract -p /opt/car.lua /data/moldova.osm.pbf`, `osrm-partition /data/moldova.osrm`, `osrm-customize /data/moldova.osrm` și `osrm-routed --algorithm mld /data/moldova.osrm`. Rulează pe rețea privată, apoi setează `RB_OSRM_URL` și o versiune de hartă distinctă. Pentru actualizări construiește datele separat, verifică puncte de control și schimbă versiunea la comutare. [OSRM Command-Line Tools](https://project-osrm.org/docs/v26.6.1/tools) · [Geofabrik Moldova](https://download.geofabrik.de/europe/moldova.html)

Construiește graful în imaginea OSRM și pe platforma folosite la servire. Pentru un server Linux, mută extrasul `.osm.pbf` și profilul Lua și execută acolo cei trei pași de pregătire. OSRM 26.9.0 pe Linux a refuzat datele `.osrm.*` generate pe macOS, iar reconstrucția pe Linux a încărcat același extras. Înregistrează versiunea OSRM, digestul imaginii și amprenta extrasului alături de `RB_ROUTING_VERSION`. [Imaginile OSRM](https://github.com/Project-OSRM/osrm-backend/pkgs/container/osrm-backend)

Pentru trafic real ori restricții de transport greu alege profilul și datele adecvate. `compose.release.yml` cere o zonă de livrare validă la pornirea API-ului. Folosește un `Polygon` sau `MultiPolygon` GeoJSON în WGS 84, cu maximum 4 MiB. Setează `RB_SERVICE_AREA_GEOJSON` pentru o geometrie scurtă ori montează un fișier în fiecare replică API. Pentru fișier, adaugă o suprascriere Compose după `compose.release.yml` și asigură accesul la citire pentru utilizatorul `10001` din container.

```yaml
services:
  api:
    environment:
      RB_SERVICE_AREA_GEOJSON_FILE: /app/routing/coverage.geojson
    volumes:
      - ./coverage.geojson:/app/routing/coverage.geojson:ro
```

Zonele interzise pot fi configurate prin `RB_EXCLUDED_GEOJSON` sau `RB_EXCLUDED_GEOJSON_FILE`, după același model. RouteBridge validează la pornire geometriile configurate, apoi verifică pinul și întreaga geometrie rutieră întoarsă de OSRM. Planificatorul testează alternativele oferite de OSRM MLD și folosește timpii, distanțele și geometriile segmentelor permise la calcul, editarea schiței și publicare. Pentru o zonă permanentă sau cu puține alternative, configurează restricția și în graful furnizorului. Schimbarea geometriei cere recalcularea schițelor în curs. [Rute alternative OSRM](https://project-osrm.org/docs/v26.6.1/http#route-service)

Pentru a reproduce proba de ocolire, folosește o firmă izolată cu graful auto Moldova din 4 decembrie 2026 și configurează în API `RB_EXCLUDED_GEOJSON_FILE` cu fișierul de test. Setează `RB_TEST_BASE`, `RB_OSRM_TEST_URL`, `RB_ROAD_OWNER` și `RB_ROAD_PASSWORD` în mediul de test și rulează `python tests/verify_osrm_detour.py`. Proba creează livrări și publică o rută sintetică. Verifică aceeași ocolire în planificarea automată, cea manuală și la publicare, apoi verifică refuzul unui plan a cărui ocolire depășește fereastra de livrare. [Zona de test](../fixtures/osrm-detour-exclusion.geojson) · [Proba HTTP](../tests/verify_osrm_detour.py)

### Profiluri rutiere pe vehicul

Vehiculele existente folosesc profilul **Implicit**, configurat prin `RB_OSRM_URL` și `RB_ROUTING_VERSION`. Pentru flote mixte publică fiecare graf pregătit la un URL privat separat. În exemplu, `truck` identifică un graf construit cu propriile reguli de acces. Schimbă `version` la fiecare actualizare a datelor sau a regulilor aplicate de acel graf. Parametrul `exclude` acceptă numai clasele pregătite pentru excludere în graful indicat. [Profiluri OSRM](https://project-osrm.org/docs/v26.6.1/profiles) · [Serviciile HTTP](https://project-osrm.org/docs/v26.6.1/http.html)

```dotenv
RB_OSRM_VEHICLE_PROFILES='{"truck":{"url":"http://osrm-truck:5000","profile":"truck","version":"md-truck-2026-12-04","exclude":"low_bridge"}}'
```

În **Flotă și ture → Vehicule → Profil rutier**, selectează profilul aprobat pentru vehicul. Configurația acceptă până la nouă profiluri suplimentare. Accesul, costul și geometria sunt evaluate pe graful vehiculului. Un pin fără drum în raza de 150 m pentru un profil poate rămâne accesibil altui profil. Planificarea manuală, validatorul și publicarea folosesc aceleași matrice. După schimbarea profilului sau a versiunii grafului, recalculează schițele. RouteBridge blochează schimbarea profilului cât timp vehiculul este alocat unei rute publicate sau în revizie.

Pentru proba cu un camion de 12 t, copiază profilul de exemplu în directorul de profile al versiunii OSRM 26.9.0, alături de `car.lua` și biblioteca `lib`. Construiește al doilea graf cu `osrm-extract --profile /cale/profile/hgv-12t.example.lua --output /cale/date/moldova-hgv /cale/date/moldova.osm.pbf`, apoi rulează `osrm-partition` și `osrm-customize` pe `moldova-hgv.osrm`. Pornește graful pe un URL privat separat. Configurează profilul `truck` cu acel URL, `profile` egal cu `driving` și o versiune proprie. Pentru graful de referință al Moldovei din 4 decembrie 2026, setează `RB_OSRM_TRUCK_TEST_URL` pe lângă variabilele probei auto și rulează `python tests/verify_osrm_mixed.py` într-o firmă izolată. Proba creează două rute sintetice. [Profilul de referință](../infra/osrm/hgv-12t.example.lua) · [Proba pe cele două grafuri](../tests/verify_osrm_mixed.py)

Exemplul folosește un vehicul de 3,7 m înălțime, 2,55 m lățime, 10 m lungime și 12.000 kg, cu plafon de viteză de 85 km/h. Profilul prioritizează accesul și restricțiile de viraj semnalate pentru `hgv` și moștenește filtrele dimensionale din profilul OSRM. Califică dimensiunile și masele vehiculelor folosite efectiv, semnalizarea locală și acoperirea extrasului. Restricțiile condiționale din teren cer verificare separată. [Profilurile OSRM](https://project-osrm.org/docs/v26.6.1/profiles)

Califică fiecare graf cu puncte de control și restricții cunoscute din zona operată. Include cel puțin un drum permis mașinii și interzis camionului, o limită de acces pe sens și o oprire fără drum compatibil în rază.

Căutarea folosește până la trei treceri de optimizare în bugetul solverului și până la 45 de secunde pentru verificarea segmentelor. După prima propunere validată, solverul poate folosi bugetul rămas pentru a căuta o propunere mai ieftină. O propunere mai ieftină este acceptată după verificarea segmentelor și a constrângerilor. Dacă încercarea este întreruptă, rezultatul păstrează varianta validată. API-ul indică timpul verificării în `result.routing_validation_ms` și, la o întrerupere a serviciului, cauza în `result.routing_refinement_error`. Numărul de alternative rutiere depinde de variantele oferite de motor. Dacă ele nu permit o propunere completă, verifică mesajul din **Planificare**, pinurile, accesul și regulile configurate. [Contractul API](../contracts/openapi.yaml)

Pentru modelele demonstrative, setarea ambelor variabile OSRM aplică aceeași rețea rutieră și datelor sintetice. În **Planificare**, subtitlul identifică sursa planului. După schimbarea sursei sau versiunii, recalculează planurile nepublicate înainte de a le edita sau publica.

### Configurarea geocodării

Pentru pilot, configurează geocoderul administrat de operator sau un serviciu contractual prin `RB_GEOCODER_URL`. Confirmă ce componente ale adresei pot fi trimise, regiunea de procesare, durata de păstrare în cache și drepturile de utilizare a rezultatelor. Serviciul Nominatim public are cote, limitează cererile periodice și exclude transmiterea de date personale sau confidențiale. [Politica serviciului Nominatim public](https://operations.osmfoundation.org/policies/nominatim/)

Opțional, configurează un al doilea geocoder privat sau contractual în `RB_GEOCODER_FALLBACK_URL`. Ambele servicii trebuie să accepte contractul `/search` compatibil Nominatim și filtrele structurate pentru Moldova. Al doilea primește cererea dacă primul este indisponibil sau nu oferă o potrivire pentru localitate, stradă și număr. Aprobă separat transmiterea adresei către al doilea furnizor și verifică-i acoperirea pe eșantionul pilotului. Fiecare apel consumă o unitate din aceeași cotă a firmei. Dacă al doilea furnizor nu răspunde, candidații deja găsiți rămân disponibili pentru verificare. Rezultatele unei interogări incomplete nu se păstrează în cache. [Interogările structurate Nominatim](https://nominatim.org/release-docs/5.3/api/Search/)

În **Livrări → Verifică pinul**, caută candidați după localitate, stradă, număr și, dacă este disponibil, raion. Un pin confirmat din aceeași firmă este propus când textul și componentele coincid și istoricul indică un singur punct. Candidații furnizorului se ordonează după localitatea efectivă, stradă și număr. Când ambele denumiri precizează tipul, o stradelă cu același nume apare după strada căutată. Indicația **Numărul imobilului corespunde** cere și o potrivire a localității și a străzii. Dispecerul verifică poziția pe hartă și confirmă. În producție, serverul refuză confirmarea coordonatelor din zonele configurate ca excluse.

Stilul MapLibre și datele rutiere au condiții distincte de utilizare. Verifică licența și atribuirea vizibilă pentru sursele stilului, inclusiv la lățimi mici. Datele OpenStreetMap din extrasul folosit pentru rutare sunt distribuite sub ODbL, cu obligații de atribuire. Pentru un serviciu de tile-uri folosește furnizorul prevăzut în configurație și verifică separat condițiile de cache și de utilizare offline. [OpenStreetMap și ODbL](https://www.openstreetmap.org/copyright) · [Politica serviciului public de tile-uri](https://operations.osmfoundation.org/policies/tiles/)

Pentru evaluarea adreselor, folosește un eșantion autorizat cu exemple urbane, rurale, fără număr și cu denumiri ambigue. Compară candidatul cu pinul confirmat de dispecer și consemnează separat potrivirile corecte, corecțiile, rezultatele ambigue, lipsa rezultatului și latența. Înregistrează furnizorul, versiunea datelor și aria măsurată. Păstrează setul și rezultatele detaliate în spațiul autorizat al firmei.

## Copii și restaurare

`infra/backup.py` împachetează dumpul PostgreSQL și imaginile de dovadă confirmate în baza de date. Inventarul și dumpul folosesc același snapshot PostgreSQL. Arhiva semnată înregistrează ora `captured_at` și, când schema le include, numărul de rezultate logistice confirmate și în așteptare. Arhivele existente din formatul 1 pot fi restaurate și dacă aceste câmpuri lipsesc. Din dump sunt excluse rândurile sesiunilor și contoarele temporare ale cererilor HTTP. Utilizatorii se autentifică din nou după restaurarea logică. GnuPG semnează fluxul și îl criptează pentru cheia de recuperare. La verificare, utilitarul compară semnătura arhivei cu amprenta furnizată de operator și verifică SHA-256 pentru dump și fiecare imagine. Pentru rulare sunt necesare Python 3.11+, GnuPG și utilitarele PostgreSQL compatibile cu serverul. [Snapshot sincronizat în PostgreSQL](https://www.postgresql.org/docs/17/app-pgdump.html#APP-PGDUMP-OPTIONS)

Ține cheia privată de decriptare în custodie, în afara contului de aplicație și a serverului care face copiile. Calculatorul de backup are cheia publică de recuperare și cheia de semnare. Calculatorul de restaurare are cheia privată de recuperare și cheia publică de semnare. Preia amprentele complete din inventarul de chei de încredere. Păstrează separat `RB_CREDENTIAL_KEY` și `RB_MFA_KEY` aferente datelor recuperate. Verificarea și restaurarea folosesc temporar spațiu pentru arhiva decriptată în directorul indicat prin `--work-dir`. Folosește un volum criptat și cu acces restrâns, cu spațiu suficient pentru arhivă și fotografii.

1. Pune platforma în întreținere, lasă operațiile active să se încheie și oprește toate procesele care scriu în baza și volumul sursă. Ține-le oprite până se încheie `create`. Într-o instalare nativă setează conexiunea operatorului prin variabilele `PGHOST`, `PGPORT`, `PGUSER` și `PGPASSFILE`. În exemple, `$proofs` este directorul `RB_PROOF_DIR`, `$archive` este o cale nouă pentru copie, iar `$scratch` este directorul de lucru de pe volumul criptat.

```powershell
python infra/backup.py create --database routebridge --proofs $proofs --archive $archive --signer $signer --recipient $recipient
python infra/backup.py verify --archive $archive --signer $signer --work-dir $scratch
```

În Compose, cu baza pornită și traficul oprit, copiază directorul de dovezi centralizat în spațiul criptat și folosește `--compose` înainte de `create`. `$proofs` trebuie să fie o cale nouă în acest exemplu. După încheierea cu succes a comenzii `create`, revino din întreținere și mută copia în depozitul de backup cu acces separat. [Docker container cp](https://docs.docker.com/reference/cli/docker/container/cp/)

```powershell
docker compose stop -t 60 web api
$apiContainer = docker compose ps --all --quiet api | Select-Object -First 1
docker container cp "${apiContainer}:/app/proofs" $proofs
python infra/backup.py --compose create --database routebridge --proofs $proofs --archive $archive --signer $signer --recipient $recipient
docker compose start api web
```

2. Creează o bază de recuperare goală din `template0` cu PostGIS disponibil pe server. Pregătește rolul de runtime și granturile sale implicite din [scriptul de inițializare](../infra/init-db.sh), cu rolul de migrare care va deține obiectele restaurate. Alege un nou director `$restoredProofs` pe volumul privat, cu directorul părinte existent. Rulează restaurarea cu serviciile de destinație oprite.

```powershell
createdb --template=template0 routebridge_recovery
python infra/backup.py restore --database routebridge_recovery --proofs $restoredProofs --archive $archive --signer $signer --work-dir $scratch
```

3. Compară inventarul afișat. Importul logic și comparația cu manifestul semnat au loc în aceeași tranzacție, sub o blocare care serializează restaurările către aceeași bază. Utilitarul publică directorul verificat de dovezi înainte să confirme tranzacția. Un dump incomplet, un inventar diferit sau o eroare la publicarea directorului anulează importul. După verificarea că baza este goală, poți relua comanda corectată pe aceeași destinație.

Dacă procesul sau conexiunea se întrerupe după apariția directorului, păstrează destinația izolată până verifici starea bazei și amprentele fișierelor. Dacă baza a rămas goală, reia restaurarea cu o cale nouă pentru dovezi. Dacă importul s-a confirmat, verifică inventarul restaurat înainte de a folosi directorul existent. [Restaurarea PostgreSQL](https://www.postgresql.org/docs/17/app-pgrestore.html)

Acordă utilizatorului de runtime acces privat la volumul restaurat. Imaginea API din Compose folosește UID și GID `10001`. Pornește aplicația de recuperare cu baza și volumul noi, accesul de runtime și cheile aferente. Verifică accesul autorizat la dovezi și reluarea joburilor rămase. Păstrează conexiunile CRM izolate în timpul exercițiului și reconciliază comenzile, rutele, rambursul și operațiile externe înainte de a redeschide conexiunile. [Generarea scriptului de restaurare](https://www.postgresql.org/docs/17/app-pgrestore.html) · [Oprirea `psql` la prima eroare](https://www.postgresql.org/docs/17/app-psql.html#APP-PSQL-VARIABLES)

Pentru exercițiul sintetic de reluare a unei scrieri, rulează metoda Maven `CrmRecoveryTest#createsPendingWriteForBackupRecovery` cu `RB_CRM_INTEGRATION_DB` spre baza de test și `RB_CRM_BACKUP_FIXTURE_ID_FILE` spre un fișier nou. Creează backupul după ieșirea testului și restaurează-l într-o bază separată. Rulează metoda `CrmRecoveryTest#resumesAnOutboxJobRestoredFromBackup` cu `RB_CRM_INTEGRATION_DB` spre destinație și cu ID-ul salvat în `RB_CRM_RESTORED_WRITE`. Proba folosește un furnizor HTTP simulat și verifică aplicarea o singură dată. [Testul de recuperare CRM](../backend/src/test/java/md/routebridge/CrmRecoveryTest.java)

Arhivele create de la V25 exclud fișierele pentru care accesul a fost retras și păstrează identificatorii cererilor semnate în manifest. O arhivă mai veche rămâne criptată până la expirarea din politica de backup. Dacă restaurezi o astfel de copie, păstrează destinația izolată și pornește API-ul cu `RB_PROOF_RETENTION_CRON=-` și `RB_PROOF_RECONCILIATION_CRON=-` pentru a aplica migrațiile cu selecția retenției și reconcilierea periodică suspendate. Reaplică cererile din cea mai recentă arhivă de încredere disponibilă. Comanda poate fi repetată pe aceeași destinație.

```powershell
python infra/backup.py replay-proof-erasures --database routebridge_restore --archive $latestArchive --signer $signer --work-dir $scratch
```

Lasă workerul să golească coada în destinația izolată. La reaplicarea unei cereri, acesta actualizează proiecția logistică a comenzii înainte de eliminarea fișierului. Scrierile CRM din coadă sunt reverificate pentru accesul la dovezi și pentru permisiunea de a trimite datele semnatarului. Verifică absența fișierelor, refuzul descărcării și starea documentară din rezultatul sursei înainte de a reconecta utilizatorii și integrările. Pentru cererile înregistrate după ultima arhivă verificată, folosește evidența operațională a firmei. Reconciliază protecțiile și termenele înainte de a reactiva selecția automată.

Planifică exerciții periodice la volumul pilotului. Copia logică acoperă momentul capturii. Pentru ținta comercială din plan, de cel mult 15 minute RPO și patru ore RTO, configurează și testează un backup de bază, arhivarea continuă a jurnalelor PostgreSQL și recuperarea consecventă a volumului de dovezi. O restaurare fizică sau PITR poate reface sesiunile active de la momentul restaurat. Pe destinația izolată, după aplicarea migrațiilor, golește `spring_session_attributes`, `spring_session` și `request_address_windows` înainte de a redeschide accesul utilizatorilor. [PostgreSQL PITR](https://www.postgresql.org/docs/17/continuous-archiving.html)

### Recuperare la un punct WAL comun cu dovezile

Pregătește un backup fizic de bază finalizat și arhivarea continuă WAL pe stocarea de recuperare. Cu toți scriitorii RouteBridge opriți, folosește contul autorizat PostgreSQL pentru a marca punctul comun și a sigila dovada în aceeași arhivă cu inventarul. Opțiunea cere un server primar cu arhivarea activată și drepturi pentru `pg_create_restore_point`, `pg_control_system` și `pg_switch_wal`. Folosește un director privat de unde contul de backup poate citi segmentele WAL brute finalizate. Contul API rămâne cu drepturile de runtime. [Funcțiile PostgreSQL pentru backup](https://www.postgresql.org/docs/18/functions-admin.html#FUNCTIONS-BACKUP)

```sh
python infra/backup.py create --wal-restore-point --wal-archive-dir "$walArchive" \
  --database routebridge --proofs "$proofs" --archive "$archive" --signer "$signer" --recipient "$recipient"
python infra/backup.py verify --archive "$archive" --signer "$signer" --work-dir "$scratch" --wal-archive-dir "$walArchive"
```

Cu `--wal-archive-dir`, comanda închide segmentul prin `pg_switch_wal()` și așteaptă până la 120 de secunde pentru fișierul final. `--wal-archive-timeout` ajustează așteptarea. Manifestul semnat păstrează `wal_restore_point.name`, `lsn`, `file`, `system_id`, `size_bytes` și `sha256`. Verifică separat dacă întregul lanț de la backupul fizic este disponibil pe destinația de recuperare. Arhivele anterioare fără amprenta segmentului rămân restaurabile. Citește-le cu `verify` fără `--wal-archive-dir` și folosește o captură nouă pentru metrica WAL verificată. [Arhivarea WAL și alegerea punctului de revenire](https://www.postgresql.org/docs/18/continuous-archiving.html)

Pornește copia fizică izolată cu `recovery.signal`, `restore_command` pentru arhiva WAL și `recovery_target_name` din manifest. Setează `recovery_target_action='pause'` și păstrează API-ul oprit. După oprirea replay-ului la punctul țintă, rulează comanda cu conexiunea către copia izolată. Utilitarul cere semnătura de încredere, identificatorul clusterului și poziția WAL exactă. Compară inventarul PostgreSQL și restaurează numai fișierele într-un director nou. [Setările PostgreSQL de recuperare](https://www.postgresql.org/docs/17/runtime-config-wal.html)

```sh
python infra/backup.py restore-proofs --database routebridge --proofs "$restoredProofs" --archive "$archive" \
  --signer "$signer" --work-dir "$scratch" --wal-archive-dir "$walArchive"
```

Cu `--wal-archive-dir`, aceeași comandă verifică din nou digestul semnat înainte de a publica dovezile. Pentru o arhivă mai veche, semnată fără digest WAL, folosește `restore-proofs` fără acest argument. CI repetă proba cu două instanțe PostgreSQL izolate pe socketuri Unix. Comanda locală este `python tests/verify_pitr_recovery.py --pg-bin "$(pg_config --bindir)"`.

După verificarea dovezilor, promovează serverul izolat prin `pg_wal_replay_resume()`, curăță sesiunile și contoarele temporare și aplică cererile de retragere mai recente. Verifică o autentificare nouă, o descărcare autorizată în firma corectă și refuzul din altă firmă. Arhivele fără un punct WAL semnat rămân utilizabile pentru restaurarea logică. [Controlul replay-ului PostgreSQL](https://www.postgresql.org/docs/17/functions-admin.html#FUNCTIONS-RECOVERY-CONTROL)

Pentru calificarea la volumul pilotului, înregistrează în UTC momentul incidentului simulat, începutul restaurării și momentul în care aplicația recuperată trece probele prin HTTPS. RTO curge de la incident până la trecerea probelor și include pregătirea destinației și aducerea arhivelor. Notează separat durata restaurării propriu-zise. Pentru RPO, folosește ora ultimei operații dinaintea incidentului pe care o verifici complet în destinație. Alege o predare de control și verifică în aceeași probă starea, rambursul și amprenta dovezii confirmate. Verifică și o operație efectuată după punctul ales pentru recuperare. Consemnează separat punctul recuperat al bazei și punctul comun cu dovezile. Păstrează în raport intervalele, numărul de livrări și de fișiere, volumul în octeți și digesturile imaginilor pe care ai rulat proba. Criteriile pilotului sunt RPO de cel mult 15 minute și RTO de cel mult 4 ore. [Criteriile de lansare](plan-productie.md#criterii-de-lansare)

### Reconcilierea volumului de dovezi

`RB_PROOF_RECONCILIATION_CRON` programează verificarea, implicit la 02:15 UTC. Operația verifică directoarele firmelor înregistrate. Fișierele finale mai vechi de 24 de ore fără o încărcare confirmată sau încă activă ajung în `.quarantine/<firmă>/<dovadă>/` sub `RB_PROOF_DIR`. Fișierele temporare abandonate mai vechi de 24 de ore sunt curățate. La ștergerea autorizată a unei dovezi, workerul curăță și copiile ei din carantină.

Alerta `RouteBridgeProofStorageMismatch` semnalează erori de scanare și dovezi confirmate care lipsesc sau diferă ca dimensiune ori amprentă SHA-256 de registrul PostgreSQL. Scanarea citește fișierele în flux. API-ul verifică întreaga imagine înainte de descărcare, inclusiv la cererea unui interval de octeți. Dacă dovada e indisponibilă sau diferă, răspunsul este `503 PROOF_STORAGE_UNAVAILABLE` până la reparare. Identificatorii operaționali apar în jurnalul privat. Dacă telefonul mai are fișierul, retrimiterea prin API a acelorași octeți repară copia confirmată. Pentru restul cazurilor, compară inventarul și amprentele din backup, păstrează carantina pe volumul privat și aplică politica firmei după verificare. Arhiva semnată cuprinde dovezile confirmate din inventarul PostgreSQL. [Regulile Prometheus](../infra/prometheus-rules.yml)

Pentru replicile care folosesc același volum, Prometheus păstrează o singură alertă pentru grupul de colectare. Pragul de cinci minute continuă când raportarea trece la altă replică. Măsurătorile pe replică rămân disponibile pentru diagnostic. Proba de release scurtează intervalul scanării doar în mediul ei sursă și verifică rezultatul pe ambele replici. [Proba pe imaginile de release](../tests/verify-release-stack.sh)

## Acces de suport și răspuns la incidente

1. Deschide un tichet operațional cu ora UTC, firma afectată, simptomul, impactul și codul erorii. Adaugă ID-ul jobului sau `request_id` din răspunsul API, plus `X-Request-Id` dacă este disponibil. Începe cu metricile agregate și cu rezultatele filtrate de proprietar. Omite din tichet adresele de livrare, telefoanele, imaginile, tokenurile și căile secrete ale callbackurilor.
2. Dacă diagnosticul cere acces în firmă, proprietarul aprobă în tichet scopul, persoana nominală, rolul minim și ora de expirare. Folosește o invitație obișnuită din **Echipă**. Operatorul urmărește termenul, iar proprietarul revocă accesul din **Echipă** la încheiere sau la termen. Verifică revocarea și notează acțiunile efectuate. Diagnosticul de infrastructură folosește conturile nominale separate de conturile aplicației.
3. Dacă sursa CRM e indisponibilă, compară ultima scanare reușită cu jurnalul și cu datele de pe portal. Dacă un secret a fost expus, rotește-l în sistemul emitent și actualizează conexiunea. Pentru o adresă de callback expusă, rotește calea și configurează adresa nouă la furnizor. Dacă incidentul afectează integritatea rutelor, oprește publicările afectate și coordonează cu dispecerul starea încărcărilor și retururilor. Curierii pot avea rezultate salvate local care trebuie reconciliate.
4. Păstrează probele incidentului cu acces restrâns. Pentru o restaurare, folosește o destinație izolată și procedura de mai sus. Verifică integritatea datelor, accesul la dovezi, rezultatele locale ale curierilor, starea rambursurilor și scrierile CRM înainte de redeschidere. Înregistrează impactul final și cronologia, apoi folosește canalele și termenele contractuale agreate cu firma pentru comunicare.

## Limite de utilizare și date personale

Evenimentele locale rămân asociate firmei, contului și dispozitivului. Sistemul de operare sau browserul poate elimina stocarea locală. Verifică acest caz pe dispozitivele pilot și păstrează procedura de reconciliere cu dispecerul. [Expirarea copiei și sincronizarea rezultatelor](#expirarea-copiei-și-sincronizarea-rezultatelor)

Pentru staging și producție folosește TLS, chei diferite, baze separate, copii criptate, domenii CRM aprobate și audit de acces. Stabilește retenția, procedura de ștergere și contractele cu furnizorii în funcție de pilot. Verificarea bazei pe două firme este inclusă în testul local. Verificarea rolului de migrare și a izolării nivelului de rețea se repetă pe configurația utilizată în producție.

## Importul asistat din extensie

Instalează extensia 0.4 după actualizarea aplicației web. Pentru loturile pregătite cu o versiune anterioară, repetă citirea folosind codul de asociere.

1. În firma de destinație, configurează sursa **Fișiere / extensie** cu originea paginii CRM. Deschide **Conexiuni**, apoi **Profil** pentru sursa respectivă. Copiază codul de asociere pentru extensie.
2. Deschide lista CRM în Chrome sau Edge. Apasă **Citește tabelele afișate**, alege tabelul și mapează ID-ul stabil, adresa și data livrării. Dacă o comandă are mai multe livrări, deschide **Câmpuri opționale** și mapează cheia livrării. Introdu codul de asociere și originea HTTPS a instalației RouteBridge. La **Pregătește importul**, extensia verifică din nou tabelul. Dacă datele ori structura s-au schimbat, cere recitirea.
3. Deschide un dialog **Importă livrări** fără fișier selectat în firma de destinație. Redeschide extensia și apasă **Trimite în fila activă**, apoi previzualizează și confirmă importul. Extensia verifică sursa asociată și atașează lotul la dialogul verificat. Dacă ai selectat deja un fișier sau ai redeschis dialogul între timp, păstrează fișierul curent și pornește transferul dintr-un dialog gol. După o întrerupere sau un răspuns întârziat, poți reîncerca până la expirarea celor 15 minute de la pregătirea lotului. Aplicația deduplică ID-urile în cadrul sursei și al firmei.

Extensia citește tabele HTML și grile ARIA vizibile în documentul principal. Tabelul trebuie să aibă un singur rând de antet, iar fiecare rând de date trebuie să corespundă coloanelor afișate. Când lista declară mai multe rânduri sau coloane, un total necunoscut ori poziții care indică omisiuni, extensia marchează acoperirea ca parțială. În celelalte cazuri afișează numărul citit și acoperirea totală necunoscută. Pentru o listă dintr-un cadru încorporat, deschide lista direct. Pentru reconcilierea completă a unei liste paginate sau virtualizate, folosește profilul API verificat sau exportul furnizorului. [Pozițiile din grilele ARIA](https://www.w3.org/WAI/ARIA/apg/practices/grid-and-table-properties/) · [Permisiunea pentru fila activă](https://developer.chrome.com/docs/extensions/develop/concepts/activeTab)

Când Bitrix24 ori amoCRM sincronizează deja aceeași comandă, verifică potrivirile între surse înainte de planificare. Dacă folosești exporturi CSV și import direct pentru aceeași listă, reconciliază loturile istorice deoarece CSV-ul obișnuit folosește sursa comună de fișiere.

CI rulează extensia instalată în Chrome for Testing pe o bază demo cu două firme sintetice. Pentru a repeta proba local, rulează `node tests/extension-browser.mjs` cu `RB_TEST_BASE` pentru mediul demo izolat și `RB_BROWSER_EXECUTABLE` pentru Chrome for Testing 158 sau o versiune compatibilă. Setează `RB_SECOND_OWNER` și `RB_SECOND_PASSWORD` pentru a include proba de izolare între firme.

## Calificarea pilotului

Pe staging, pregătește un CSV autorizat cu `source_record_id,classification` pentru întreaga selecție accesibilă contului CRM. Pentru Bitrix24 Sale în modul pe expediere, adaugă `delivery_key` și trece o linie per expediere, cu o cheie precum `shipment:101`. Pentru fluxurile cu o singură livrare per comandă, cheia implicită este `main`. Cu o conexiune configurată pentru citire și o mapare activă, utilitarul compară aria scanării, cheile, clasificările și duplicatele. Pe un lot de test stabil, `--check-replay` retrimite aceeași cerere și cere apoi o scanare nouă. Proba verifică întoarcerea aceluiași job la retrimitere și păstrarea ID-urilor livrărilor eligibile sau blocate între scanări. Raportul include numărătorile și amprenta reviziei profilului de la începutul probei. O schimbare a profilului în timpul probei întoarce codul 1. Raportul agregat exclude identificatorii operațiilor și ai înregistrărilor.

Pentru eșantionul geografic pregătește minimum 500 de rânduri `delivery_id,segment,lat,lon,radius_m`, unde coordonatele sunt referința verificată și raza este toleranța stabilită pentru fiecare adresă. Utilitarul măsoară răspunsurile aplicației pe segmente și latența p95. Raportează separat numărul imobilului potrivit în afara razei, adresele incomplete și erorile furnizorului. Adresele ambigue și acuratețea intrării se revizuiesc și manual. Cu același CSV, comanda `snap` verifică racordarea punctelor de referință la graful privat OSRM. Ea folosește raza de 150 m din planificare și raportează distanța p95 pentru punctele racordate.

```sh
python tests/qualify_pilot.py crm UUID_CONEXIUNE /cale/privata/referinta-crm.csv --check-replay
python tests/qualify_pilot.py crm UUID_CONEXIUNE /cale/privata/referinta-crm.csv --check-replay --write-job UUID_JOB_SCRIERE
python tests/qualify_pilot.py crm-record UUID_CONEXIUNE /cale/privata/raport-crm.json --state fixture_verified
python tests/qualify_pilot.py crm-write UUID_JOB_SCRIERE
python tests/qualify_pilot.py addresses /cale/privata/referinta-adrese.csv
python tests/qualify_pilot.py snap /cale/privata/referinta-adrese.csv --profile driving
for shape in 50:2 100:5 200:10; do
  python tests/verify_osrm.py --stops "${shape%:*}" --vehicles "${shape#*:}" \
    --solver-seconds 30 --cache-pairs --samples 20 --proposal-p95-limit-seconds 90 \
    > "rutare-${shape%:*}.json"
done
```

Configurează `RB_PILOT_BASE`, `RB_PILOT_EMAIL`, `RB_PILOT_PASSWORD` în mediul de lucru autorizat. Pentru `snap`, setează `RB_OSRM_TEST_URL` către motorul privat și alege profilul instalat. Proba completă OSRM folosește și `RB_TEST_BASE`, `RB_ROAD_OWNER` și `RB_ROAD_PASSWORD` și creează date sintetice în firma de staging dedicată. Înrolează administratorul din RouteBridge. Rulează probele dintr-un terminal interactiv, unde poți introduce fără afișare codul unic de autentificare. Califică scrierea CRM pe un câmp logistic dintr-un lot controlat și verifică recitirea și automatizările. În Bitrix24, mutarea între categorii are propriul eveniment, disponibil prin aplicație. Pentru profilul asistat cu webhook, scanarea periodică verifică și ieșirile dintre categorii. [Evenimente Bitrix24](https://apidocs.bitrix24.com/api-reference/crm/deals/events/index.html) · [API amoCRM](https://www.amocrm.ru/developers/content/crm_platform/leads-api)

Cu `--cache-pairs`, fiecare eșantion folosește două joburi cu aceleași livrări, ture și pinuri. API-ul trebuie să raporteze întâi calcularea matricei și apoi citirea ei din cache. Modul măsoară cache-ul persistent RouteBridge. Motorul OSRM rămâne pornit. Raportul include separat coada, matricea, solverul, validarea și geometria. Pragul p95 se aplică fiecărei serii, iar utilitarul publică a doua propunere și recitește opririle și geometriile. `--fixture-seed` permite refacerea setului de pinuri într-o firmă de probă nouă. Dacă rulezi 20 de perechi în mai puțin de zece minute, probele pot depăși plafonul implicit de 30 de joburi. Ajustează `RB_PLANNING_REQUESTS_PER_10_MINUTES` în instanța de test izolată sau distribuie probele între ferestrele de cotă. [Utilitarul OSRM](../tests/verify_osrm.py)

Pentru a măsura geocoderul secundar, folosește două instanțe de staging cu același furnizor principal și același eșantion autorizat. Configurează al doilea furnizor pe instanța candidată. Setează `RB_PILOT_CANDIDATE_BASE`, `RB_PILOT_CANDIDATE_EMAIL` și `RB_PILOT_CANDIDATE_PASSWORD` pentru aceasta. Dacă importul a generat ID-uri diferite, adaugă coloana `candidate_delivery_id` la CSV. La o clonă care a păstrat ID-urile, coloana este opțională. Păstrează adresele și punctele de referință fixe pe durata probei.

```sh
python tests/qualify_pilot.py compare-addresses /cale/privata/referinta-adrese.csv
```

Raportul agregat verifică potrivirile câștigate și pierdute, inclusiv când primul candidat iese din rază, dar lista păstrează o potrivire. Numărul minim implicit este de 500 de perechi comparabile. Adresele diferite, componentele incomplete, duplicatele detectate, pinurile refolosite și erorile API apar separat. Comanda întoarce codul 1 dacă numărul comparabil scade sub minim, dacă referințele diferă sau dacă API-ul semnalează erori de serviciu. Ritmul implicit este de cel puțin 2,1 secunde între perechi pentru cota implicită care poate contoriza două apeluri la o adresă. Pentru o cotă mai mică sau un mediu partajat ajustează `--interval`.

Pentru un profil cu scriere, include `--write-job` în comanda `crm` și folosește operația `CRM_WRITE` a predării testate. Lista JSON `/v1/sync-jobs` afișează ID-urile și orele din jurnalul firmei active. Utilitarul verifică `DONE`, `SENT`, recitirea valorii la furnizor și corespondența cu aceeași conexiune și revizie a profilului. Dacă o scriere istorică nu conține revizia, generează o probă nouă. Comanda separată `crm-write` rămâne disponibilă pentru verificarea stării unui job. Compară în portal valoarea din câmpul logistic aprobat și efectul asupra automatizărilor. Profilul Bitrix24 Sale se califică prin proba de citire.

Scanarea CRM eliberează workerul după cel mult 24 de pagini confirmate sau când se termină pagina procesată la expirarea unui interval de 12 secunde. Cursorul se salvează înainte de reluare, iar pauza programată păstrează încercările disponibile. `RB_CRM_SCAN_PAGE_LIMIT` stabilește plafonul (implicit 1.200, între 2 și 2.400) pentru totalul paginilor din cele două treceri ale reconcilierii complete. La plafon, jurnalul raportează scanarea incompletă. Rezultatul unei scanări încheiate consemnează `pages_scanned`. Pe surse mari, `crm --sync-timeout 1800` așteaptă până la 30 de minute pentru fiecare scanare. Dacă timpul de așteptare expiră, jobul rămâne disponibil în jurnal. Măsoară volumul și durata pe portalul autorizat înainte să ajustezi plafonul.

La finalul scanării complete, RouteBridge caută separat prin ID comenzile cunoscute care lipsesc din ultima trecere. Salvează răspunsul și cursorul în aceeași tranzacție și lasă următoarea conexiune să ruleze după cel mult 24 de comenzi verificate sau la expirarea intervalului de lucru. Raportul include numărul `objects_reconciled` separat de paginile listate. Un obiect refuzat cu `404` apare cu `CRM_OBJECT_NOT_VISIBLE` pentru verificare. Anularea folosește starea explicită primită de la sursă.

Redirecționează raportul JSON produs de `crm` într-un fișier privat. După ce l-ai revizuit împreună cu rezultatele din portal, folosește `crm-record` din contul proprietarului sau administratorului. Comanda calculează amprenta fișierului original și cere consemnarea pentru revizia din raport. API-ul refuză o revizie depășită chiar dacă maparea se schimbă între citirea profilului și salvare. `fixture_verified` consemnează o probă sintetică. Alege `--state qualified` după probele relevante pe contul real instalat. Pentru rapoarte întocmite manual, verifică revizia prin `GET /v1/connections/{id}/profile`, calculează SHA-256 al fișierului și consemnează amprenta în **Conexiuni → Profil**. O schimbare a profilului, a mapării sau a schemei 1C cere o calificare nouă. O calificare consemnată eronat se poate retrage din același dialog.

Proba OSRM importă livrări sintetice distincte și publică un plan pe zi de test, cu aceeași flotă și aceleași puncte. Recitește rutele publicate și verifică prezența fiecărei livrări exact o dată, cu geometrie disponibilă. Raportul JSON conține rezultatele individuale și p95. Înregistrează separat `queue_ms`, timpul cumulat în coadă inclusiv înaintea unei reîncercări, și `proposal_ms`, timpul serverului de la crearea jobului până la salvarea rezultatului. `matrix_ms` și `solver_ms` descriu încercarea care a salvat rezultatul. `proposal_seconds` include cererea și verificările din client. Pragul din comandă folosește `proposal_ms`. Datele istorice pot avea valori nule. [Contractul statusului planului](../contracts/openapi.yaml)

Pentru o probă de cost, rulează `python tests/verify_osrm.py --stops 200 --vehicles 10 --solver-seconds 5 --compare-baseline`. Utilitarul validează și o referință care împarte aceleași opriri pe sectoare și le ordonează după începutul ferestrei. Raportul compară distanța, durata și costul pe aceleași opriri, ture și tarife. Opțiunea pornește două joburi per eșantion. În pilot, completează comparația cu planul folosit de client și cu distanțele și costurile observate în execuție.

