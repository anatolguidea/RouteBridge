# Operarea RouteBridge

## Componente și izolare

Aplicația web și PWA rulează în același domeniu cu API-ul. Serverul verifică rolul și apartenența la firmă, iar DB folosește chei străine compuse cu `tenant_id`. Workerul de optimizare primește intervale, cantități, costuri și matrice. Secretele de CRM rămân în aplicația server.

## Staging și producție

`RouteBridge release images` construiește imaginile API, solver și web pentru Linux amd64 dintr-un commit `main` cu CI verde. Introdu URL-ul HTTPS al stilului MapLibre și preia referințele `RB_API_IMAGE`, `RB_OPTIMIZER_IMAGE`, `RB_WEB_IMAGE` cu digest din artefactul rulării. Testează aceste imagini în staging și folosește aceleași referințe la promovare. [Workflow de release](../.github/workflows/release.yml)

Pregătește câte un fișier de configurare protejat pentru staging și producție cu variabilele din `compose.release.yml`. Folosește o bază PostgreSQL/PostGIS și un rol de runtime distincte per mediu. Configurează SSL și verificarea certificatului PostgreSQL în URL-ul JDBC conform furnizorului. Administratorul bazei instalează PostGIS și acordă rolului de runtime acces la schemă și la tabelele create de rolul de migrare. Containerul de migrare se încheie înainte de pornirea API-ului. Rolul de runtime rămâne activ în API. [Configurarea de release](../compose.release.yml) · [Modelul de granturi](../infra/init-db.sh)

Folosește domenii HTTPS și porturi loopback distincte. Proxy-ul TLS direcționează traficul web și `/callbacks/` către `127.0.0.1:RB_PORT`. El setează `X-Real-IP` din adresa clientului verificată la intrare. Configurează `RB_INGRESS_PROXY_IP` cu adresa exactă a acestui proxy, așa cum o vede containerul web. Browserul nu furnizează valoarea de încredere. Proxy-ul aplicației rescrie `X-Forwarded-For` pentru API, iar limita de autentificări folosește adresa astfel validată. Exclude calea de callback și parametrii sensibili din jurnalele proxy-ului. [Modulul Nginx pentru adresele clienților](https://nginx.org/en/docs/http/ngx_http_realip_module.html)

Configurează URL-urile private pentru OSRM și geocoder, versiunea grafului, domeniile CRM autorizate, secrete distincte pentru MFA și CRM și colectorul Prometheus pe rețeaua internă. Configurația de release dezactivează accesul conturilor și firmelor demo, inclusiv dintr-o bază existentă, cere cookie Secure și activează MFA administrativ.

```sh
docker compose --env-file /cale/privata/routebridge-staging.env -f compose.release.yml -p routebridge-staging config --quiet
docker compose --env-file /cale/privata/routebridge-staging.env -f compose.release.yml -p routebridge-staging pull
docker compose --env-file /cale/privata/routebridge-staging.env -f compose.release.yml -p routebridge-staging up -d --wait
```

Verifică `/actuator/health` prin domeniul public, apoi autentificarea, MFA, importul și o rută de test. Confirmă alerta de probă. Dacă ai folosit variabilele `RB_BOOTSTRAP_*` la prima instalare, șterge-le din configurația protejată după înrolarea proprietarului și recreează containerul API. Execuția depinde de păstrarea volumului privat `proofs`. Include volumul și cheile în exercițiul de restaurare. Păstrează digesturile versiunii precedente și testează compatibilitatea cu migrația înainte de a reveni la ele. [Procedura de recuperare](#copii-și-restaurare)

Planurile folosesc o zi și un depozit, cu întoarcere la depozit. Un curier și un vehicul pot avea câte o tură activă pe zi. Greutățile sunt în grame, volumele în centimetri cubi, distanțele în metri și duratele în secunde. Costul estimat este exprimat ca sumă în unități minore înmulțite cu 3.000. Plata încasată ține de registrul operațional, cu sume întregi în unități minore.

Coada persistă tipul, tentativa, disponibilitatea, lease-ul și generația revendicării. CRM și optimizarea au lucrători separați de tratarea cererilor. Pentru diagnostic, urmărește stările din Sincronizare și Planificare, identificatorii joburilor și `/actuator/health`. Configurația locală dezactivează jurnalizarea URL-urilor care pot conține secrete de callback.

## Verificări de securitate la livrare

Jobul `security` din GitHub Actions rulează la fiecare actualizare și cerere de integrare. Rulează aceleași verificări local pe Linux sau Windows x86-64 ori pe macOS Apple Silicon, cu Git, Java 21, Maven și Python 3.13 cu pip.

```sh
python infra/security-check.py secrets
python infra/security-check.py dependencies
```

Verificarea de secrete rulează local pe fișierele incluse în depozit și pe istoricul Git disponibil. Valorile detectate sunt mascate. Verificarea dependențelor folosește inventarul Maven, versiunile din `web/package-lock.json` și pachetele rezolvate separat pentru optimizator și teste. OSV primește numai metadate despre numele și versiunile pachetelor. Scriptul verifică SHA-256 pentru executabilele descărcate și returnează o eroare dacă detectează o problemă sau dacă o probă eșuează. [Gitleaks](https://github.com/gitleaks/gitleaks) · [OSV Scanner](https://google.github.io/osv-scanner/)

Buildul imaginilor API, web și solver aplică actualizările disponibile ale distribuției peste o imagine de bază fixată prin digest. CI scanează imaginile construite cu OSV și publică raportul în jurnal. Verifică alertele rămase și disponibilitatea remedierilor înainte de promovarea digesturilor testate. Poți scana și imagini locale cu `python infra/security-check.py images --image routebridge-api --image routebridge-optimizer --image routebridge-web` dintr-un mediu cu Docker. [Scanarea imaginilor cu OSV](https://google.github.io/osv-scanner/usage/scan-image)

## Sincronizare și alerte

| Sursă | Configurație verificată local | Probă pentru calificarea la client |
| --- | --- | --- |
| Bitrix24 | CRM Classic, tranzacții `entityTypeId=2`, webhook de intrare pentru citire, notificări autentificate prin tokenul webhookului de ieșire și câmp logistic dedicat pentru scriere. | Verifică permisiunile, câmpurile și valorile de etapă pe portalul ales. Compară ID-urile din CRM după prima scanare și verifică o anulare și o scriere logistică. Smart Process și Sale Orders cer profile separate. |
| amoCRM | API v4, lead-uri și contacte, token autorizat, reînnoire OAuth, notificări asociate contului și scriere în câmpul logistic mapat. | Verifică fluxul de reînnoire, abonamentul, drepturile, semnalele pentru lead-uri și contacte și regulile declanșate de actualizarea câmpului. Kommo cere calificarea profilului propriu. |
| API RouteBridge | Cheie per sursă, loturi cu revizie de comandă, idempotency, anulare explicită și rezultat per element. | Confirmă cheia stabilă de comandă și livrare în aplicația care trimite datele. Testează reluarea aceluiași lot și retrimiterea unei versiuni mai vechi. |
| CSV și XLSX | CSV UTF-8 sau foaie XLSX selectată, mapare confirmată și rezultat per rând. Extensia Chromium poate exporta dintr-un tabel HTML vizibil. | Verifică antetele, formatul datei, unitățile și acoperirea pe fișierele clientului. Pentru extensie, verifică interfața CRM și controlul selecției înainte de instalarea pentru utilizatori. |

### Testarea și activarea mapării CRM

Din **Conexiuni → Configurează**, alege fluxul din lista CRM și setează pentru fiecare etapă efectul **Eligibilă**, **Anulează** sau **Ignoră**. Identificatorii furnizorului sunt afișați alături de denumiri. Dacă schimbi fluxul în formular, alege din nou regulile etapelor. Testul și activarea verifică dacă etapele selectate din catalog există în flux. Dacă furnizorul refuză accesul la listă, poți folosi **Introdu ID-urile manual** și testa maparea pe comenzi cunoscute. [Fluxuri și etape Bitrix24](https://github.com/bitrix24/b24restdocs/blob/main/tutorials/crm/how-to-get-lists/how-to-get-deal-funnels.md) · [Fluxuri și etape amoCRM](https://www.amocrm.ru/developers/content/crm_platform/leads_pipelines)

Alege câmpurile după etichetă și ID. Pentru scrierea rezultatelor, folosește un câmp logistic dedicat și verifică permisiunile înainte de activare. **Opțiuni de test și JSON** permite și editarea directă a mapării.

Butonul **Testează maparea** citește până la 30 de comenzi prin filtrul fluxului. Pentru cazuri cunoscute poți indica până la 12 ID-uri, separate prin spațiu sau virgulă. Compară valorile CRM cu cele normalizate și verifică motivele pentru date respinse ori incomplete. Testul arată valorile implicite pentru fereastră și durata opririi. O dată amoCRM furnizată ca timestamp folosește fusul firmei. Telefonul din contactul asociat, când regula e activă și comanda nu oferă numărul, este verificat în timpul sincronizării. [Filtrarea tranzacțiilor Bitrix24](https://apidocs.bitrix24.com/api-reference/crm/universal/crm-item-list.html) · [Filtrarea lead-urilor amoCRM](https://www.amocrm.ru/developers/content/crm_platform/filters-api)

Testul citește comenzile și validează datele în memorie. În PostgreSQL înregistrează amprentele configurației și contextul testului. Administratorul care a rulat testul are 30 de minute pentru a activa aceeași mapare. O schemă modificată, o reautorizare, o altă versiune activă sau un alt fus al firmei impun retestare. Dacă eșantionul e gol sau omite un caz important, rulează testul din nou cu ID-uri cunoscute înainte de import.

Configurează calea de callback pe domeniul HTTPS al instalației. Pentru Bitrix24, creează webhookul de ieșire pentru tranzacțiile relevante și salvează separat tokenul webhookului în **Conexiuni → Configurează → Notificări CRM**. RouteBridge verifică domeniul portalului și tokenul webhookului. Pentru amoCRM, configurează evenimentele lead-urilor și contactelor către calea secretă și păstrează contul autorizat. Rotirea căii o retrage imediat pe cea veche. [Webhookuri Bitrix24](https://apidocs.bitrix24.com/local-integrations/local-webhooks.html) · [Formatul notificărilor amoCRM](https://www.amocrm.ru/developers/content/crm_platform/webhooks-format)

Callbackul primește `202` după salvarea semnalului. Inbox-ul păstrează amprenta și identificatorii relevanți. Workerul recitește comenzile indicate, iar schimbările de contact și loturile care depășesc pragul de citire punctuală pornesc o scanare completă. Evenimentele sosite în timpul scanării rămân disponibile pentru următorul job. Dacă sursa încă așteaptă o mapare, semnalele rămân în inbox până la prima sincronizare. Citirile punctuale păstrează separat momentul ultimei scanări complete. Semnalele finalizate expiră după șapte zile.

Sincronizarea salvează fiecare pagină și cursorul ei în aceeași tranzacție. La reluare începe de la următoarea pagină neconfirmată. După a doua scanare, comenzile încă active în RouteBridge și absente din acea scanare sunt recitite individual. O comandă inaccesibilă este semnalată pentru verificare. Pentru amoCRM, poți introduce tokenurile existente sau alege **Cod din integrarea amoCRM** și furniza codul, Client ID, Client secret și Redirect URI înregistrat exact în integrare. Backendul schimbă codul pe perechea de tokenuri, verifică identitatea contului și stochează perechea criptat. La reautorizare verifică același cont. Rotația persistă perechea într-o tranzacție proprie înainte de reluarea cererii. [Documentația amoCRM OAuth](https://www.amocrm.ru/developers/content/oauth/step-by-step)

Toți workerii instalației folosesc același buget PostgreSQL. Pentru Bitrix24, RouteBridge lasă 750 ms între cererile către același domeniu și suspendă separat metoda unui webhook când furnizorul raportează cel puțin 360 de secunde cumulate. Pentru amoCRM, intervalul minim este de 34 ms pe cont și de 200 ms pe integrație. Credențialele fără `Client ID` folosesc un buget comun cu interval de o secundă. Configurează domeniul canonic al portalului pe fiecare conexiune. [Limitele Bitrix24](https://apidocs.bitrix24.com/limits.html) · [Limitele amoCRM](https://www.amocrm.ru/developers/content/api/recommendations)

La o limitare, jobul revine în coadă cu cursorul păstrat. Așteptarea impusă de bugetul local păstrează încercările disponibile. `QUERY_LIMIT_EXCEEDED` la Bitrix24 suspendă portalul, iar `OPERATION_TIME_LIMIT` suspendă metoda cu webhookul respectiv timp de cinci minute când răspunsul nu include `Retry-After`. Când sincronizarea amoCRM primește `402`, conexiunea trece în starea Abonament expirat și pollingul automat se oprește pentru sursă. După reactivarea accesului, pornește sincronizarea din Conexiuni. [Erorile Bitrix24](https://apidocs.bitrix24.com/settings/performance/limits.html) · [Erorile amoCRM](https://www.amocrm.ru/developers/content/crm_platform/error-codes)

Rezultatul tentativei de livrare și intenția de scriere se salvează în aceeași tranzacție. Intenția păstrează câmpul aprobat la acel moment. Workerul citește obiectul după ID și confirmă scrierea doar când recitește valoarea așteptată. După o întrerupere, recitirea permite confirmarea unei valori deja aplicate. Un rezultat local mai nou înlocuiește intenția veche, inclusiv când maparea a dezactivat scrierea între timp. O conexiune dezactivată anulează intențiile rămase. [Conversia câmpurilor Bitrix24](https://apidocs.bitrix24.com/api-reference/crm/universal/crm-item-update.html) · [Tranzacțiile amoCRM](https://www.amocrm.ru/developers/content/crm_platform/leads-api)

În **Sincronizare**, deschide detaliile scrierii pentru stare, eroare și încercări. Dacă eroarea indică un câmp aprobat schimbat, verifică maparea activă înainte de reluare. Jobul istoric poate folosi numai câmpul din intenția inițială. Instalează V17 cu workerii opriți, astfel încât scrierile vechi să primească destinația din istoricul mapării înainte de reluarea cozii.

Dispeceratul și Planificarea afișează sursele CRM cu mapare activă care așteaptă sincronizarea, au date învechite sau întâmpină o eroare de acces. Data ultimei sincronizări reușite folosește fusul firmei. Pragul implicit este 20 de minute. Pragul efectiv este cel puțin dublul intervalului de polling pentru a permite următoarea încercare. După o remapare sau reautorizare, sursa așteaptă o sincronizare reușită pentru noua configurație. Planificarea poate continua pe baza livrărilor importate și afișează avertismentul.

Pentru colectare, setează `RB_MONITORING_TOKEN` ca secret aleatoriu din 32–128 de caractere Base64URL. Păstrează valoarea și în fișierul de credențiale montat în Prometheus. Scrape-ul folosește API-ul din rețeaua privată. Proxy-ul web expune numai `/actuator/health`. Metricile de aplicație au etichete de tip job, stare, etapă sau rezultat și agregă numeric toate firmele. [Spring Boot Actuator](https://docs.spring.io/spring-boot/4.1/reference/actuator/endpoints.html)

```yaml
rule_files:
  - prometheus-rules.yml
scrape_configs:
  - job_name: routebridge
    metrics_path: /actuator/prometheus
    scrape_interval: 30s
    authorization:
      type: Bearer
      credentials_file: /run/secrets/routebridge-monitoring-token
    static_configs:
      - targets: ["api:8080"]
```

Montează [regulile](../infra/prometheus-rules.yml) lângă configurația colectorului și configurează destinatarul Alertmanager în staging. Adresa `api:8080` este internă rețelei Compose. Indicatorii acoperă disponibilitatea colectării, cozi eligibile și lease-uri expirate, actualitatea CRM, vârsta scrierilor în așteptare, conflictele de execuție primite de server, rate limiting-ul CRM, durata matricei, durata solverului și rezultatele optimizării. Evenimentele care așteaptă încă pe un telefon fără internet devin observabile de server după reconectare. [Configurare Prometheus](https://prometheus.io/docs/prometheus/latest/configuration/configuration/)

Pentru o alertă de coadă, identifică mai întâi tipul de job și verifică ultima încercare în jurnal. Pentru surse CRM, deschide Conexiuni, compară ultima sincronizare cu jurnalul și verifică accesul. După restabilirea sursei, reconcilierea sau reluarea unui job urmează fluxul din Sincronizare.

## Progresul și anularea planificării

În **Planificare**, starea calculului se actualizează pe măsură ce workerul pregătește datele, calculează distanțele și timpii, repartizează opririle și verifică rezultatul. Afișajul distinge așteptarea inițială de o reîncercare și prezintă cauza disponibilă dacă execuția eșuează. Calculele încheiate înainte de V21 apar în istoric fără etapă.

Înainte de calcul, harta arată depozitul și pinurile eligibile. După calcul poți alege **Pinuri**, **Rute** sau **Pinuri și rute**. În vederea combinată, opririle repartizate au numărul din rută, iar cele rămase în plan apar ca pinuri simple.

După publicare, planul rămâne pe ecran. **Deschide execuția** trece la monitorizarea livrărilor. Când revii în **Planificare**, se deschide ultimul plan disponibil pentru ziua aleasă. **Opriri de planificat** revine la pinurile eligibile pentru un calcul nou.

Cu **Formează rutele manual**, repartizează opririle pe ture și ordonează-le. Serverul calculează timpii pe rețeaua rutieră, verifică ferestrele, pauzele, capacitățile și celelalte constrângeri și păstrează ordinea aleasă. Propunerea rezultată folosește aceeași verificare înainte de publicare ca planul automat.

Calculul automat ține cont de costurile fixe, de distanță și de timp încă de la repartizare. Pentru ordinea propusă, aplicația păstrează o plecare mai târzie când respectă ferestrele și reduce costul estimat fără a amâna întoarcerea. Verifică valorile per vehicul în **Flotă și ture** pentru ca estimarea să reflecte costurile firmei.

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

**Ruta pe hartă** afișează traseul publicat și opririle numerotate ale curierului conectat. În modul offline afișează traseul descărcat pe un fundal simplu.

În **Ruta mea → Detalii rută**, alege **Descarcă itinerarul**. Fișierul HTML poate fi deschis sau imprimat după descărcare, inclusiv fără conexiune. Numele fișierului și antetul identifică ziua, ruta și versiunea. Antetul afișează și planul cu revizia folosită la publicare, fusul orar și momentul primirii datelor pe dispozitiv.

Opririle păstrează ordinea din ruta publicată. Pentru opririle de efectuat, copia include adresa, ora estimată, coordonatele și detaliile necesare livrării. Retururile și rezultatele locale au etichete proprii. Expirarea copiei din aplicație cere o nouă descărcare din server înainte de a genera un alt fișier. Un fișier deja salvat rămâne în descărcările dispozitivului. Verifică versiunea cu dispecerul când folosești o copie de rezervă după o modificare de rută.

### Expirarea copiei și sincronizarea rezultatelor

Copia din PWA expiră la zece ore de la ultima citire reușită a rutei de pe server. Aplicația ascunde opririle, închide formularul de rezultat rămas deschis și elimină datele rutei din IndexedDB la expirare sau când browserul îi permite să ruleze din nou. Rezultatele deja salvate pe telefon rămân în coadă.

Ieșirea din cont ascunde ruta și curăță copia locală în browser, inclusiv când există mai multe file deschise. Pentru o ieșire offline, PWA închide sesiunea de server după reconectare, când aplicația poate rula. Curierul care a salvat rezultate offline se autentifică din nou în același cont, selectează aceeași firmă și verifică sincronizarea. Dispecerul tratează eventualele conflicte în **Execuție → Reconciliere**.

## Dovezi de livrare

În PWA, după **Confirmă încărcarea**, deschide **Acte la încărcare → Scanează un act**. Pentru actele de la destinație, deschide **Dovezi** în oprirea cu rezultatul înregistrat. Actele se capturează cu camera ca imagini JPEG sau PNG, de cel mult 5 MiB fiecare.

După o predare, deschide **Semnează primirea**. Destinatarul introduce prenumele și numele de familie și semnează pe telefon. **Salvează semnătura** păstrează numele și desenul PNG de cel mult 1 MiB ca o singură dovadă. Poți închide dialogul când dovada apare ca salvată pe telefon.

La reconectare, PWA sincronizează mai întâi rezultatul. O dovadă pentru un rezultat acceptat se leagă la tentativă. Dacă rezultatul ajunge la reconciliere, fișierul se leagă la evenimentul respectiv, fără să înregistreze o predare sau o încasare. În ambele cazuri, PWA elimină copia din coada telefonului după confirmarea fișierului de către server. O trimitere întreruptă se reia când aplicația poate rula din nou cu acces la rețea.

CI rulează `tests/pwa-offline-browser.mjs` în WebKit pe o firmă sintetică. Proba pornește de la planul manual și verifică modurile hărții și publicarea. În PWA verifică harta descărcată, actele, fotografia, confirmarea semnată, rezultatul și rambursul, cu redeschidere offline și sincronizare unică după reconectare. Aceeași probă se poate rula în Chromium cu argumentul `chromium`. [Proba de browser](../tests/pwa-offline-browser.mjs)

În **Dovezi salvate pe telefon** poți verifica fișierele rămase, reîncerca trimiterea sau elimina local un fișier cu confirmare. Opțiunea de a descărca o copie scrie fișierul în descărcările dispozitivului. Folosește-o în procedura de recuperare agreată cu firma. Coada este separată pe firmă și cont, persistă după logout și are o limită de 100 de fișiere sau 50 MiB. Sistemul de operare sau browserul poate elimina stocarea aplicației. Un rezultat respins rămâne cu dovada locală pentru verificare.

În **Execuție**, dispecerul poate deschide actele de încărcare ale rutei și dovezile opririi sau ale evenimentului din **Evenimente de reconciliat**. Fiecare încărcare, tentativă sau eveniment acceptă până la patru dovezi disponibile ori în curs de încărcare. Exportul firmei include metadatele și legătura cu contextul operațional. Fișierele disponibile sunt păstrate în volum privat și incluse în copia de siguranță.

### Aplicarea unui rezultat la reconciliere

În **Execuție → Evenimente de reconciliat**, consultă dovezile disponibile și alege **Revizuiește**. Dialogul arată oprirea, rezultatul și ora raportate de curier, ora primirii și cauza conflictului. Poți consemna evenimentul, îl poți închide ca duplicat sau îl poți escalada. Un eveniment escaladat poate fi revăzut dacă rezultatul devine verificabil.

Opțiunea **Aplică rezultatul verificat** este disponibilă când aceeași oprire rămâne alocată unei rute deschise și încărcate, coletul se află în custodia curierului și oprirea încă permite înregistrarea tentativei. Bifează verificarea rezultatului și explică observația în audit. Dacă livrarea sau ruta s-a schimbat între citire și salvare, urmează condițiile afișate după reîncărcarea datelor.

Pentru o predare cu ramburs datorat sau declarat, dialogul arată ambele valori și modalitatea declarată, dacă există. Introdu suma verificată, moneda și modalitatea de plată. Introdu 0 după ce ai verificat că nu s-a încasat nimic. Confirmarea înscrie cel mult o tentativă și o singură încasare dacă suma verificată este pozitivă. Istoricul păstrează raportarea curierului, dovezile și confirmarea dispecerului. La următoarea sincronizare, curierul vede rezultatul aplicat. O tentativă eșuată sau amânată păstrează coletul în inventar până la înregistrarea returului.

### Păstrarea și eliminarea dovezilor

În **Setări firmă → Retenția dovezilor de livrare**, proprietarul poate configura între 7 și 3650 de zile de la încărcarea fișierului. Politica automată pornește dezactivată. După activare, aplicația selectează până la 200 de dovezi expirate per firmă la minutul 23 al fiecărei ore UTC. Proprietarul poate previzualiza numărul pentru o durată și confirma eliminarea unui lot conform politicii salvate.

În **Execuție → Dovezi**, proprietarul poate proteja un fișier care trebuie păstrat. Protecția îl exclude din loturi și trebuie ridicată înaintea unei eliminări individuale. Pentru eliminarea individuală, proprietarul alege motivul și confirmă. Accesul și includerea în export încetează imediat. Tentativa și registrul de ramburs rămân în istoric.

Workerul încearcă să ștergă fișierele la 15 secunde. O eroare de volum sau de acces lasă cererea în coadă, cu reîncercare după cinci minute. Dacă numărul din **Fișiere în așteptarea ștergerii** persistă, verifică montarea volumului privat, permisiunile și mesajele `Proof erasure delayed` din jurnalul serverului. După ștergere rămân identificatorul și auditul operației.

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

Pentru trafic real ori restricții de transport greu trebuie ales profilul și sursa de date aferente. Controlul geometriei la ieșire verifică zonele date prin configurație. Când traseul ales de motor intersectează o excludere, aplicația respinge soluția. Pentru redirecționare în jurul zonei configurează restricțiile în graful rutier al furnizorului.

Pentru modelele demonstrative, setarea ambelor variabile OSRM aplică aceeași rețea rutieră și datelor sintetice. În **Planificare**, subtitlul identifică sursa planului. După schimbarea sursei sau versiunii, recalculează planurile nepublicate înainte de a le edita sau publica.

Pentru pilot, configurează geocoderul administrat de operator sau un serviciu contractual prin `RB_GEOCODER_URL`. Confirmă ce componente ale adresei pot fi trimise, regiunea de procesare, durata de păstrare în cache și drepturile de utilizare a rezultatelor. Serviciul Nominatim public are cote, limitează cererile periodice și exclude transmiterea de date personale sau confidențiale. [Politica serviciului Nominatim public](https://operations.osmfoundation.org/policies/nominatim/)

În **Livrări → Verifică pinul**, caută candidați după localitate, stradă, număr și, dacă este disponibil, raion. Un pin confirmat din aceeași firmă este propus când textul și componentele coincid și istoricul indică un singur punct. Candidatul furnizorului cu numărul potrivit apare înaintea pozițiilor orientative. Dispecerul verifică poziția pe hartă și confirmă. În producție, serverul refuză confirmarea coordonatelor din zonele configurate ca excluse.

Stilul MapLibre și datele rutiere au condiții distincte de utilizare. Verifică licența și atribuirea vizibilă pentru sursele stilului, inclusiv la lățimi mici. Datele OpenStreetMap din extrasul folosit pentru rutare sunt distribuite sub ODbL, cu obligații de atribuire. Pentru un serviciu de tile-uri folosește furnizorul prevăzut în configurație și verifică separat condițiile de cache și de utilizare offline. [OpenStreetMap și ODbL](https://www.openstreetmap.org/copyright) · [Politica serviciului public de tile-uri](https://operations.osmfoundation.org/policies/tiles/)

Pentru evaluarea adreselor, folosește un eșantion autorizat cu exemple urbane, rurale, fără număr și cu denumiri ambigue. Compară candidatul cu pinul confirmat de dispecer și consemnează separat potrivirile corecte, corecțiile, rezultatele ambigue, lipsa rezultatului și latența. Înregistrează furnizorul, versiunea datelor și aria măsurată. Păstrează setul și rezultatele detaliate în spațiul autorizat al firmei.

## Copii și restaurare

`infra/backup.py` împachetează dumpul PostgreSQL și imaginile de dovadă confirmate în baza de date. GnuPG semnează fluxul și îl criptează pentru cheia de recuperare. La verificare, utilitarul compară semnătura arhivei cu amprenta furnizată de operator și verifică SHA-256 pentru dump și fiecare imagine. Pentru rulare sunt necesare Python 3.11+, GnuPG și utilitarele PostgreSQL compatibile cu serverul.

Ține cheia privată de decriptare în custodie, în afara contului de aplicație și a serverului care face copiile. Calculatorul de backup are cheia publică de recuperare și cheia de semnare. Calculatorul de restaurare are cheia privată de recuperare și cheia publică de semnare. Preia amprentele complete din inventarul de chei de încredere. Păstrează separat `RB_CREDENTIAL_KEY` și `RB_MFA_KEY` aferente datelor recuperate. Verificarea și restaurarea folosesc temporar spațiu pentru arhiva decriptată în directorul indicat prin `--work-dir`. Folosește un volum criptat și cu acces restrâns, cu spațiu suficient pentru arhivă și fotografii.

1. Pune platforma în întreținere, lasă operațiile active să se încheie și oprește toate procesele care scriu în baza și volumul sursă. Ține-le oprite până se încheie `create`. Într-o instalare nativă setează conexiunea operatorului prin variabilele `PGHOST`, `PGPORT`, `PGUSER` și `PGPASSFILE`. În exemple, `$proofs` este directorul `RB_PROOF_DIR`, `$archive` este o cale nouă pentru copie, iar `$scratch` este directorul de lucru de pe volumul criptat.

```powershell
python infra/backup.py create --database routebridge --proofs $proofs --archive $archive --signer $signer --recipient $recipient
python infra/backup.py verify --archive $archive --signer $signer --work-dir $scratch
```

În Compose, cu baza pornită și traficul oprit, copiază directorul de dovezi centralizat în spațiul criptat și folosește `--compose` înainte de `create`. `$proofs` trebuie să fie o cale nouă în acest exemplu. După încheierea cu succes a comenzii `create`, revino din întreținere și mută copia în depozitul de backup cu acces separat. [Docker container cp](https://docs.docker.com/reference/cli/docker/container/cp/)

```powershell
docker compose stop -t 60 web api
$apiContainer = docker compose ps --all --quiet api
docker container cp "${apiContainer}:/app/proofs" $proofs
python infra/backup.py --compose create --database routebridge --proofs $proofs --archive $archive --signer $signer --recipient $recipient
docker compose start api web
```

2. Creează o bază de recuperare goală din `template0` cu PostGIS disponibil pe server. Pregătește rolul de runtime și granturile sale implicite din [scriptul de inițializare](../infra/init-db.sh), cu rolul de migrare care va deține obiectele restaurate. Alege un nou director `$restoredProofs` pe volumul privat, cu directorul părinte existent. Rulează restaurarea cu serviciile de destinație oprite.

```powershell
createdb --template=template0 routebridge_recovery
python infra/backup.py restore --database routebridge_recovery --proofs $restoredProofs --archive $archive --signer $signer --work-dir $scratch
```

3. Compară inventarul afișat. Acordă utilizatorului de runtime acces privat la volumul restaurat. Imaginea API din Compose folosește UID și GID `10001`. Pornește aplicația de recuperare cu baza și volumul noi, accesul de runtime și cheile aferente. Verifică accesul autorizat la dovezi și reluarea joburilor rămase. Păstrează conexiunile CRM izolate în timpul exercițiului și reconciliază comenzile, rutele, rambursul și operațiile externe înainte de a redeschide conexiunile. Dacă importul bazei a reușit și promovarea dovezilor a eșuat, păstrează mediul izolat și reia operația cu o bază nouă după rezolvarea cauzei.

Arhivele create de la V25 exclud fișierele pentru care accesul a fost retras și păstrează identificatorii cererilor semnate în manifest. O arhivă mai veche rămâne criptată până la expirarea din politica de backup. Dacă restaurezi o astfel de copie, păstrează destinația izolată și pornește API-ul cu `RB_PROOF_RETENTION_CRON=-` pentru a aplica migrațiile și a suspenda selecția automată. Reaplică cererile din cea mai recentă arhivă de încredere disponibilă. Comanda poate fi repetată pe aceeași destinație.

```powershell
python infra/backup.py replay-proof-erasures --database routebridge_restore --archive $latestArchive --signer $signer --work-dir $scratch
```

Lasă workerul să golească coada în destinația izolată. Verifică absența fișierelor și refuzul descărcării înainte de a reconecta utilizatorii. Pentru cererile înregistrate după ultima arhivă verificată, folosește evidența operațională a firmei. Reconciliază protecțiile și termenele înainte de a reactiva selecția automată.

Planifică exerciții periodice la volumul pilotului. Copia logică acoperă momentul capturii. Pentru ținta comercială din plan, de cel mult 15 minute RPO și patru ore RTO, configurează și testează un backup de bază, arhivarea continuă a jurnalelor PostgreSQL și recuperarea consecventă a volumului de dovezi. [PostgreSQL PITR](https://www.postgresql.org/docs/17/continuous-archiving.html)

## Acces de suport și răspuns la incidente

1. Deschide un tichet operațional cu ora UTC, firma afectată, simptomul, impactul și codul erorii. Adaugă ID-ul jobului sau `request_id` din răspunsul API, plus `X-Request-Id` dacă este disponibil. Începe cu metricile agregate și cu rezultatele filtrate de proprietar. Omite din tichet adresele de livrare, telefoanele, imaginile, tokenurile și căile secrete ale callbackurilor.
2. Dacă diagnosticul cere acces în firmă, proprietarul aprobă în tichet scopul, persoana nominală, rolul minim și ora de expirare. Folosește o invitație obișnuită din **Echipă**. Operatorul urmărește termenul, iar proprietarul revocă accesul din **Echipă** la încheiere sau la termen. Verifică revocarea și notează acțiunile efectuate. Diagnosticul de infrastructură folosește conturile nominale separate de conturile aplicației.
3. Dacă sursa CRM e indisponibilă, compară ultima scanare reușită cu jurnalul și cu datele de pe portal. Dacă un secret a fost expus, rotește-l în sistemul emitent și actualizează conexiunea. Pentru o adresă de callback expusă, rotește calea și configurează adresa nouă la furnizor. Dacă incidentul afectează integritatea rutelor, oprește publicările afectate și coordonează cu dispecerul starea încărcărilor și retururilor. Curierii pot avea rezultate salvate local care trebuie reconciliate.
4. Păstrează probele incidentului cu acces restrâns. Pentru o restaurare, folosește o destinație izolată și procedura de mai sus. Verifică integritatea datelor, accesul la dovezi, rezultatele locale ale curierilor, starea rambursurilor și scrierile CRM înainte de redeschidere. Înregistrează impactul final și cronologia, apoi folosește canalele și termenele contractuale agreate cu firma pentru comunicare.

## Limite de utilizare și date personale

Evenimentele locale rămân asociate firmei, contului și dispozitivului. Sistemul de operare sau browserul poate elimina stocarea locală. Verifică acest caz pe dispozitivele pilot și păstrează procedura de reconciliere cu dispecerul. [Expirarea copiei și sincronizarea rezultatelor](#expirarea-copiei-și-sincronizarea-rezultatelor)

Pentru staging și producție folosește TLS, chei diferite, baze separate, copii criptate, domenii CRM aprobate și audit de acces. Stabilește retenția, procedura de ștergere și contractele cu furnizorii în funcție de pilot. Verificarea bazei pe două firme este inclusă în testul local. Verificarea rolului de migrare și a izolării nivelului de rețea se repetă pe configurația utilizată în producție.

## Importul asistat din extensie

1. Deschide lista CRM în Chrome sau Edge. Apasă **Citește tabelele afișate**, alege tabelul și mapează ID-ul stabil, adresa și data livrării. Dacă o comandă are mai multe livrări, mapează și cheia livrării.
2. Introdu originea HTTPS a instalației RouteBridge și apasă **Pregătește importul**. Extensia verifică din nou tabelul. Dacă datele ori structura s-au schimbat, cere recitirea și o nouă confirmare.
3. Deschide RouteBridge, autentifică-te în firma corectă și deschide **Importă livrări**. Redeschide extensia și apasă **Trimite în fila activă**, apoi previzualizează și confirmă importul în aplicație. Lotul pregătit este disponibil 15 minute în sesiunea browserului. Sursa din dialog este originea site-ului citit, iar ID-urile sunt deduplicate în cadrul sursei și firmei.

Acoperirea se referă la tabelul afișat. Pentru pagini virtualizate și tabele paginate folosește profilul API verificat sau un export complet al furnizorului. Când Bitrix24 ori amoCRM sincronizează deja aceeași comandă, verifică potrivirile între surse înainte de planificare. Dacă folosești exporturi CSV și import direct pentru aceeași listă, reconciliază loturile istorice deoarece CSV-ul obișnuit folosește sursa comună de fișiere. [Permisiunile extensiei](https://developer.chrome.com/docs/extensions/develop/concepts/declare-permissions)

## Calificarea pilotului

Pe staging, pregătește un CSV autorizat cu `source_record_id,classification` pentru întreaga selecție accesibilă contului CRM. Cu o conexiune citire-only și mapare deja activate, utilitarul pornește sincronizarea și compară domeniul, ID-urile, clasificările și eventualele duplicate. Pentru eșantionul geografic pregătește minimum 500 de rânduri `delivery_id,segment,lat,lon,radius_m`, unde coordonatele sunt referința verificată și raza este toleranța stabilită pentru fiecare adresă. Utilitarul măsoară răspunsurile aplicației pe segmente și latența p95. Potrivirea în rază și indicatorul furnizorului pentru numărul imobilului se raportează distinct. Adresele ambigue și acuratețea intrării se revizuiesc și manual.

```sh
python tests/qualify_pilot.py crm UUID_CONEXIUNE /cale/privata/referinta-crm.csv
python tests/qualify_pilot.py addresses /cale/privata/referinta-adrese.csv
python tests/verify_osrm.py --stops 200 --vehicles 10 --solver-seconds 30
```

Configurează `RB_PILOT_BASE`, `RB_PILOT_EMAIL`, `RB_PILOT_PASSWORD` în mediul de lucru autorizat. Proba OSRM folosește `RB_TEST_BASE`, `RB_OSRM_TEST_URL`, `RB_ROAD_OWNER` și `RB_ROAD_PASSWORD` și creează date sintetice în firma de staging dedicată. Înrolează administratorul din RouteBridge. Rulează probele dintr-un terminal interactiv, unde poți introduce fără afișare codul unic de autentificare. Repetă benchmarkul la 50, 100 și 200 de opriri, apoi califică scrierea CRM pe un câmp logistic dintr-un lot controlat și verifică recitirea și automatizările. În Bitrix24, mutarea între categorii are propriul eveniment, disponibil prin aplicație. Pentru profilul asistat cu webhook, scanarea periodică verifică și ieșirile dintre categorii. [Evenimente Bitrix24](https://apidocs.bitrix24.com/api-reference/crm/deals/events/index.html) · [API amoCRM](https://www.amocrm.ru/developers/content/crm_platform/leads-api)

