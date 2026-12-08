# Conectorul HTTP/JSON universal

Folosește profilul `generic-json-http-v1` când sistemul sursă sau un agent intermediar poate trimite comenzi JSON prin HTTPS. Pentru amoCRM v4, Bitrix24 Classic și 1C sunt disponibile profiluri cu autentificarea și operațiile proprii fiecărui furnizor.

## Conectare

1. Intră cu un cont de proprietar sau administrator. Deschide **Conexiuni → Conectează o sursă → HTTP/JSON universal**. Alege un identificator stabil pentru fiecare cont sau bază, de exemplu `depozit-centru`. Salvează cheia afișată o singură dată în seiful folosit de sistemul sursă.
2. Apasă **Mapează JSON**. Asociază `source_record_id`, `source_revision`, `source_updated_at` și `delivery_date` căilor corespunzătoare. Mapează adresa completă prin `address` sau oferă `locality` și `street`. RouteBridge compune adresa afișată când primește câmpurile structurate și include `house_number` și `district` când sunt disponibile. Păstrează ID-urile cu zerouri inițiale ca șiruri. Folosește o revizie întreagă crescătoare, o dată `YYYY-MM-DD` și un moment de actualizare cu fus orar.
3. Încarcă între 1 și 12 exemple și apasă **Verifică maparea**. Deschide **Originea câmpurilor** pentru a verifica sursa și factorul de conversie. Corectează erorile și activează versiunea. Conversia `multipliers.weight_grams: 1000` transformă kilogramele în grame. `multipliers.cod_minor: 100` transformă sumele în bani. Pentru linii de produse, mapează din `item_path` cel puțin `line_id`, `name`, `quantity` și `unit`.
4. Configurează sursa pentru `POST /v1/import-batches`. Adaugă `Authorization: Bearer …`, `Content-Type: application/json` și un `Idempotency-Key` unic pentru lot. Corpul acceptă de la 1 la 500 de înregistrări și cel mult 2 MiB. Folosește URL-ul HTTPS al instalării.

```json
{
  "schema_version": "mapped-1",
  "mapping_version": 1,
  "records": [
    {
      "document": {
        "Number": "00042",
        "Revision": 1,
        "ChangedAt": "2026-12-06T09:00:00Z",
        "DeliveryDate": "2026-12-07"
      },
      "customer": {"Name": "Ana Ceban", "Address": "Chișinău"},
      "shipment": {"WeightKg": 1.25},
      "lines": [{"key": "01", "name": "Profil", "ordered": "2.75", "assigned": "1.25", "uom": "m"}]
    }
  ]
}
```

Un răspuns `202` confirmă preluarea lotului în coadă. Citește URL-ul din `status_url` cu aceeași cheie de sursă și verifică rezultatul fiecărei înregistrări. După o întrerupere, retrimite lotul cu aceeași cheie de idempotență și aceeași versiune. Loturile noi folosesc ultima versiune activă. Pentru anulări, mapează câmpul `operation` la `cancel` și trimite același ID, aceeași cheie de livrare dacă o folosești și o revizie mai nouă. [Contractul API](../contracts/openapi.yaml)

Pentru dimensiuni, mapează împreună `length_mm`, `width_mm` și `height_mm`. Pune factorul `10` în `multipliers` pentru câmpuri de colet exprimate în centimetri. Pentru aceleași câmpuri din `item_fields`, folosește `item_multipliers`. Acesta poate converti și greutatea, volumul și numărul de ambalaje pe articol. Un set de dimensiuni complet absent rămâne necunoscut. O singură dimensiune lipsă sau o conversie care ar cere rotunjire respinge înregistrarea, iar restul lotului poate continua. [Schema mapării](../contracts/openapi.yaml)

## Rezultate și rotația cheii

Proiecția include faza comenzii, faza și custodia fiecărei expedieri și, când există un rezultat, câmpul `history`. Reviziile urmăresc publicarea rutei, acceptarea, încărcarea, drumul către adresă, sosirea și rezultatul. Retragerea rutei, returul și reprogramarea emit o revizie când modifică faza sau custodia. `history` conține ultima tentativă aplicată pentru fiecare expediere, cu rezultatul, ora declarată la execuție și starea documentară disponibilă. Dacă documentația trece din `pending` în `complete` sau apare o excepție, RouteBridge publică o revizie nouă. Proiecțiile istorice rămân disponibile în forma originală, iar `history` este opțional. [Schema proiecției](../contracts/openapi.yaml)

Sistemul sursă poate citi rezultatele logistice din `GET /v1/exchange/projections`. Fiecare răspuns include cel mult prima revizie neconfirmată a fiecărei comenzi. Aplică rezultatul și salvează `id` și ultima revizie per comandă în aceeași tranzacție. Dacă ID-ul a mai fost aplicat sau revizia locală este deja mai nouă, păstrează starea locală și confirmă primirea. Trimite confirmarea cu `PUT /v1/exchange/projections/{id}/ack` și recitește lista pentru a prelua următoarea revizie. Poți repeta o confirmare după o întrerupere. Dacă ai păstrat local un ID pentru o revizie ulterioară, API-ul răspunde `409 SOURCE_PROJECTION_PREDECESSOR_PENDING` până la confirmarea reviziei precedente. Administratorul poate roti sau revoca cheia din **Chei API**. [Contractul API](../contracts/openapi.yaml)

Când răspunsul include `deferred_retry: true`, poți reprograma o revizie care așteaptă aplicarea cu `PUT /v1/exchange/projections/{id}/defer` și `retry_after_seconds` între 1 și 3.600. RouteBridge o va oferi din nou după termen și va continua să ofere rezultatele celorlalte comenzi. Reviziile ulterioare ale aceleiași comenzi așteaptă confirmarea celei curente. Dacă repeți cererea înainte de termen, se păstrează programarea inițială. Un răspuns cu `deferred: false` indică o confirmare deja înregistrată. [Contractul API](../contracts/openapi.yaml)
