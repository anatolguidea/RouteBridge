# Schimb cu 1C

În RouteBridge, deschide **Conexiuni**, adaugă o sursă **1C OData 3**, **1C HTTP** sau **1C prin export** și asociază un identificator stabil fiecărei baze. Pentru cele două profile API, cheia din această fereastră autentifică numai baza înregistrată. Păstrează cheia și accesul local 1C în secretele serviciului. Agentul citește cheia din `RB_ONEC_ROUTE_KEY` și credențialele OData din `RB_ONEC_SOURCE_USER` și `RB_ONEC_SOURCE_PASSWORD`.

Agentul folosește Python 3.10 sau mai nou. Actualizează mai întâi API-ul RouteBridge la versiunea cu migrarea V54, apoi pornește agentul cu coada existentă.

Salvează profilul ca JSON în UTF-8. Agentul acceptă și marcajul BOM din fișierele salvate de editoare Windows. Pentru OData, configurează un fus IANA precum `Europe/Chisinau`. Pe Windows, dacă datele IANA lipsesc, instalează-le cu `py -3 -m pip install tzdata`, folosind același interpretor care pornește agentul. Pe Linux, distribuția poate furniza datele de fus orar. [Datele IANA folosite de Python](https://docs.python.org/3/library/zoneinfo.html#data-sources)

## OData 3 pe rețeaua locală

1. Copiază [profilul exemplu](profile.example.json) și mapează tipul de document, data, adresa, destinatarul, articolul și unitatea exact așa cum sunt expuse de configurația 1C. Câmpurile opționale din exemplu se păstrează când baza le publică.
2. Pe calculatorul agentului, unde interfața locală este permisă, verifică metadatele înainte de import.

   ```sh
   python3 integrations/onec/agent.py --config profil-local.json --queue coada.sqlite3 --discover
   python3 integrations/onec/agent.py --config profil-local.json --queue coada.sqlite3 --once
   ```

3. Pornește agentul fără `--once` sub managerul de servicii al firmei. Fișierul `.lock` de lângă coada SQLite limitează procesarea la un singur agent per coadă. Folosește comanda de backup pentru coadă și păstrează separat profilul. Controlează accesul la ambele. Coada conține datele comenzilor aflate în tranzit.
4. La prima conectare, agentul leagă coada de adresa RouteBridge și de UUID-ul conexiunii. Rotația standard a cheii păstrează UUID-ul și coada. Poți seta `routebridge_connection_id` în profil pentru a verifica explicit UUID-ul chiar de la prima pornire. La actualizarea unui agent mai vechi, setează UUID-ul conexiunii existente dacă în coadă au rămas date locale și agentul nu are un job RouteBridge anterior prin care să verifice destinația.
5. Agentul trimite amprenta tipului de document și a mapării. O schimbare ulterioară apare în **Conexiuni → Profil** și suspendă citirile noi. Agentul poate finaliza loturile din schema deja aprobată și poate livra rezultatele în 1C în această perioadă. Verifică metadatele propuse și folosește **Verifică starea** până când se golesc coada agentului și joburile de import acceptate de server. După aprobare, agentul citește din nou colecția completă și pornește citirea incrementală pentru schema nouă după o scanare reușită. `--full` rămâne disponibil pentru o recitire la cerere.

Agentul 1.2.6 verifică în `$metadata` fiecare segment al căilor mapate, inclusiv câmpurile din relații și din rândurile de articole. Adaugă în `expand` relațiile pe care le citesc câmpurile mapate. Pentru o relație prin altă relație, configurează în `expand` o cale cu `/`, precum `Receiver/Manager`. În mapare, calea către câmp folosește `.`. Dacă un câmp sau o relație a fost redenumită, `--discover` indică unde trebuie corectat profilul și agentul amână citirea documentelor până la corecție. [Interfața REST 1C](https://kb.1ci.com/1C_Enterprise_Platform/1C_Enterprise_Platform_Overview/Integration/REST_interface/) · [Modelul de metadate OData 3](https://www.odata.org/documentation/odata-version-3-0/common-schema-definition-language-csdl/)

Mapările `address` și `address.raw_text` sunt două denumiri pentru adresa afișată. Poți trimite separat `address.locality`, `address.district`, `address.street`, `address.house_number` și detaliile de intrare. Dacă lipsește textul afișat, agentul îl compune din stradă, număr, localitate și raion când sunt disponibile cel puțin strada și localitatea. Geocodarea poate folosi componentele deja structurate.

Măsurătorile coletului se configurează în `fields` și `factors`, iar cele ale articolelor în `item_fields` și `item_factors`. Pentru milimetri, folosește toate cele trei chei `dimensions_mm.length`, `dimensions_mm.width` și `dimensions_mm.height`. Un set complet absent este tratat ca dimensiuni necunoscute. Un set parțial sau o măsurătoare care ar cere rotunjire oprește pagina pentru verificare.

Un cursor definit pe o dată reală de modificare activează citirea incrementală, cu suprapunere de cinci minute. Agentul salvează cursorul împreună cu amprenta schemei după ultima pagină. La actualizarea unei cozi cu un cursor vechi fără amprentă, prima scanare recitește colecția și deduplică local. Dacă profilul nu are un câmp de modificare, agentul recitește colecția la fiecare ciclu.

Agentul urmează linkurile de continuare ale serviciului. Pentru răspunsurile fără linkuri folosește `$skip` în colecția ordonată după `Ref_Key` și verifică ultimul document al paginii precedente la începutul paginii noi. Dacă poziția documentului s-a schimbat, agentul păstrează cursorul anterior și loturile deja pregătite. Următorul ciclu reia scanarea de la cursorul salvat. [Interfața REST standard 1C](https://kb.1ci.com/1C_Enterprise_Platform/1C_Enterprise_Platform_Overview/Integration/REST_interface/) · [Convențiile OData 3](https://www.odata.org/documentation/odata-version-3-0/url-conventions/)

Folosește un câmp numeric monoton pentru instalațiile cu revizii expuse. Agentul generează revizii bazate pe momentul observării pentru profilele fără număr disponibil. După remaparea unui profil care folosește revizii native, documentele al căror rezultat mapat se schimbă au nevoie de o revizie nouă din sursă. Restabilește starea cozii din backup după pierderea unui disc.

## Backup, actualizare și reluare

De la versiunea 1.2.4, comanda de mai jos creează un fișier SQLite autonom, verificat, cu tranzacțiile confirmate. Poate rula în timp ce agentul lucrează și are nevoie doar de calea cozii și de o destinație nouă. Destinația trebuie să fie într-un director privat existent. Dacă fișierul există deja, comanda păstrează copia anterioară.

```sh
python3 integrations/onec/agent.py --queue coada.sqlite3 --backup-queue copii/coada-2026-12-08.sqlite3
```

Înainte de actualizare, păstrează o copie a cozii și a profilului. Oprește vechiul agent și pornește versiunea nouă cu aceeași coadă. Agentul acceptă cozile anterioare fără versiune declarată și păstrează ID-ul conexiunii, cursorul, loturile și confirmările locale. O coadă cu un format mai nou decât cel înțeles de agent cere o versiune compatibilă înainte de pornire.

Pentru recuperare, pune o copie a backupului într-o cale de lucru nouă și folosește acea cale cu `--queue`. Oprește agentul care folosește coada originală înainte de a porni copia pentru aceeași conexiune. Folosește profilul aceleiași baze și cheia activă. Agentul verifică UUID-ul conexiunii și reia verificarea joburilor deja acceptate și confirmările rămase. Copia reflectă momentul capturii. Cheile de acces rămân în secretele serviciului.

## Modul HTTP și fișiere

Modulul poate publica loturile în formatul [1.1](../../contracts/import-batch.schema.json), prin agent sau direct prin [contractul HTTP](../../contracts/openapi.yaml). Semnalul `/v1/exchange/heartbeat` stabilește ID-ul bazei și amprenta. Importul include `X-RouteBridge-Source-Schema` și o cheie de idempotentă stabilă. Păstrează ID-urile, reviziile și anulările explicite la orice reluare.

Dacă răspunsul HTTP al unui lot s-a pierdut, retrimite aceeași amprentă, aceeași cheie și același conținut. După aprobarea schemei următoare, serverul poate restitui ID-ul unui job deja acceptat pentru aceeași conexiune. Un lot vechi fără job acceptat rămâne în coadă pentru verificare.

Agentul finalizează un lot după ce fiecare rând a fost confirmat ca aplicat sau identic. O divergență de revizie, un rând respins ori un rezultat incomplet păstrează lotul și ID-ul jobului în coadă pentru verificare. Importurile păstrează ordinea, iar rezultatele de trimis în 1C continuă separat.

Pentru exporturi 1.1 programate, elimină `odata_url` din profil, declară `schema_fingerprint` și rulează comanda cu `--ingest lot.json`. Ultima comandă poate fi repetată pentru aceeași versiune a fișierului. Pentru importul asistat în browser, configurează **1C prin export** și mapează coloanele CSV/XLSX, inclusiv `source_revision`, `source_updated_at`, `operation` și `items_json`. Fiecare celulă `items_json` conține lista de articole din comanda respectivă.

## Rezultatele întoarse în 1C

Proiecția conține faza și custodia pe expediere. După o încercare de livrare, `history` include rezultatul, ora și starea documentară. Schimbările acestei stări pot genera revizii noi ale aceleiași comenzi. [Contractul rezultatelor](../../contracts/openapi.yaml)

Adaugă `projection_url` pentru un endpoint HTTP local aprobat și setează `RB_ONEC_PROJECTION_TOKEN`. Agentul livrează aceluiași endpoint fiecare rezultat cu un ID de idempotentă. Implementarea din configurația 1C persistă acel ID și ultima revizie per comandă în aceeași tranzacție cu aplicarea rezultatului. Răspunde cu `200`, `201` sau `204` după confirmare, inclusiv când rezultatul este deja aplicat sau depășit de o revizie locală mai nouă. Folosește `202` pentru prelucrare în așteptare, `409` pentru un conflict al comenzii și `422` pentru o comandă care cere corectare. Agentul 1.2.3 programează reîncercarea în RouteBridge și continuă cu celelalte comenzi. `Retry-After` poate stabili intervalul în secunde, până la 3.600. Agentul folosește implicit 60 de secunde pentru `202` și 300 pentru `409` sau `422` și înregistrează în jurnal ID-ul rezultatului amânat. După succes, agentul salvează ID-ul local și confirmă recepția în RouteBridge. API-ul oferă următoarea revizie a comenzii după acea confirmare. Funcția de reprogramare în server este disponibilă de la V60.

Profilurile sunt testate local pe date sintetice. Configurarea distinctă și calificarea a două baze reale 1C fac parte din pilot. [Referință oficială 1C pentru interfața standard OData](https://1c-dn.com/blog/methods-of-integration-with-1c-enterprise-applications/)
