---
name: RouteBridge
description: "Sistem vizual pentru dispecerat, planificarea rutelor și livrarea în teren."
colors:
  primary: "#234adc"
  action-hover: "#1b3ebf"
  action-press: "#173395"
  action-soft: "#e8eeff"
  focus: "#3158e9"
  masthead: "#14243e"
  masthead-line: "#34445f"
  positive: "#175e49"
  positive-soft: "#e6f3ec"
  warning: "#794712"
  warning-soft: "#fff1d9"
  negative: "#922d43"
  negative-soft: "#fbeaf0"
  route-1: "#284ddd"
  route-2: "#0c7c8b"
  route-3: "#a44476"
  route-4: "#956018"
  route-5: "#6153a5"
  route-6: "#2c7354"
  legend-water: "#c7def5"
  ink: "#17243a"
  ink-inverse: "#f5f8ff"
  muted: "#52627b"
  quiet: "#65748b"
  canvas: "#f2f5fb"
  rail: "#f8faff"
  surface: "#ffffff"
  soft: "#edf2fb"
  line: "#d6dfed"
  line-strong: "#abbad2"
typography:
  display:
    fontFamily: "\"IBM Plex Sans Variable\", \"Segoe UI\", Arial, sans-serif"
    fontSize: "2.28rem"
    fontWeight: 650
    lineHeight: 1.18
    letterSpacing: "-.035em"
  headline:
    fontFamily: "\"IBM Plex Sans Variable\", \"Segoe UI\", Arial, sans-serif"
    fontSize: "1.9rem"
    fontWeight: 650
    lineHeight: 1.18
    letterSpacing: "-.023em"
  title:
    fontFamily: "\"IBM Plex Sans Variable\", \"Segoe UI\", Arial, sans-serif"
    fontSize: "1.18rem"
    fontWeight: 650
    lineHeight: 1.18
    letterSpacing: "-.023em"
  body:
    fontFamily: "\"IBM Plex Sans Variable\", \"Segoe UI\", Arial, sans-serif"
    fontSize: "1rem"
    fontWeight: 400
    lineHeight: 1.5
  field:
    fontFamily: "\"IBM Plex Sans Variable\", \"Segoe UI\", Arial, sans-serif"
    fontSize: ".94rem"
    fontWeight: 400
    lineHeight: 1.5
  label:
    fontFamily: "\"IBM Plex Sans Variable\", \"Segoe UI\", Arial, sans-serif"
    fontSize: ".82rem"
    fontWeight: 600
    lineHeight: 1.32
  action:
    fontFamily: "\"IBM Plex Sans Variable\", \"Segoe UI\", Arial, sans-serif"
    fontSize: ".92rem"
    fontWeight: 620
    lineHeight: 1.22
  metric:
    fontFamily: "\"IBM Plex Sans Variable\", \"Segoe UI\", Arial, sans-serif"
    fontSize: "1.67rem"
    fontWeight: 650
    lineHeight: 1.04
rounded:
  control: ".5rem"
  panel: ".75rem"
  badge: ".32rem"
  stop-number: ".41rem"
spacing:
  compact-stack: ".8rem"
  dashboard-gap: "1rem"
  panel-gutter: "1.1rem"
  stack: "1.15rem"
  page-gutter: "2rem"
components:
  button-primary:
    backgroundColor: "{colors.primary}"
    textColor: "{colors.surface}"
    typography: "{typography.action}"
    rounded: "{rounded.control}"
    padding: ".61rem .82rem"
    height: "2.56rem"
  button-primary-hover:
    backgroundColor: "{colors.action-hover}"
  button-primary-active:
    backgroundColor: "{colors.action-press}"
  button-secondary:
    backgroundColor: "{colors.surface}"
    textColor: "#273c5a"
    typography: "{typography.action}"
    rounded: "{rounded.control}"
    padding: ".61rem .82rem"
    height: "2.56rem"
  button-text:
    textColor: "{colors.action-hover}"
    rounded: "{rounded.control}"
    padding: ".41rem .49rem"
    height: "2rem"
  input:
    backgroundColor: "{colors.surface}"
    textColor: "#405473"
    typography: "{typography.field}"
    rounded: "{rounded.control}"
    padding: ".6rem .75rem"
  nav-item-current:
    backgroundColor: "{colors.action-soft}"
    textColor: "#1839b6"
    rounded: "{rounded.control}"
    padding: ".56rem .62rem"
    height: "2.63rem"
  badge-positive:
    backgroundColor: "{colors.positive-soft}"
    textColor: "{colors.positive}"
    typography: "{typography.label}"
    rounded: "{rounded.badge}"
    padding: ".25rem .48rem"
  badge-warning:
    backgroundColor: "{colors.warning-soft}"
    textColor: "{colors.warning}"
    typography: "{typography.label}"
    rounded: "{rounded.badge}"
    padding: ".25rem .48rem"
  badge-negative:
    backgroundColor: "{colors.negative-soft}"
    textColor: "{colors.negative}"
    typography: "{typography.label}"
    rounded: "{rounded.badge}"
    padding: ".25rem .48rem"
  badge-neutral:
    backgroundColor: "{colors.soft}"
    textColor: "#465a79"
    typography: "{typography.label}"
    rounded: "{rounded.badge}"
    padding: ".25rem .48rem"
  panel:
    backgroundColor: "{colors.surface}"
    textColor: "{colors.ink}"
    rounded: "{rounded.panel}"
  map-stop:
    backgroundColor: "{colors.route-1}"
    textColor: "{colors.surface}"
    size: "1.55rem"
---

# Design System: RouteBridge

## Overview

**Creative North Star: "Orientare urbană"**

RouteBridge preia semnele utile din orientarea urbană. Antetul bleumarin fixează identitatea spațiului de lucru, panoul lateral pal grupează destinațiile, iar cobaltul indică acțiunea sau selecția curentă.

Panourile albe și separatoarele fine susțin o densitate utilă în dispecerat. În teren, ordinea rutei și starea sincronizării rămân vizibile într-o coloană. Harta demonstrativă pornește de la geografia Chișinăului, cu date OpenStreetMap din extrasul Geofabrik.

**Key Characteristics**

- O culoare urmărește ruta din listă până la linia de pe hartă și opririle numerotate.
- Româna și rusa folosesc aceeași ierarhie tipografică. Orele, totalurile și rambursurile folosesc cifre tabulare.
- Etichetele de stare sunt lizibile independent de culoare.

## Colors

Paleta folosește fundaluri reci și menține contrastul prin text bleumarin, cobalt și stări textuale.

### Primary

- **Cobalt de acțiune** pentru butoanele principale și progres. Nuanțele mai adânci marchează trecerea cursorului și apăsarea, cobaltul pal marchează selecția, iar cobaltul de focalizare conturează controlul activ de la tastatură.

### Secondary

- **Bleumarin de antet** pentru identitatea RouteBridge, în dispecerat și la curier. Separatoarele de antet delimitează sigla de contextul companiei.

### Tertiary

- **Verde, chihlimbar și vișiniu** susțin etichetele de confirmare, verificare și eroare. Fiecare culoare are un fundal pal asociat.
- **Paleta de traseu** se aplică geometriei și opririlor. Punctele confirmate din vederea generală folosesc primul cobalt de traseu. Apa și drumurile deschise rămân în plan secund.

### Neutral

- **Cerneală bleumarin** pentru titluri și informația principală. Textul secundar servește descrierilor și metadatelor, iar textul orientativ servește câmpurilor.
- **Straturi albastre și albe** pentru fundalul general, navigare, panouri, selecții neutre și anteturile tabelelor. Conturul mai ferm marchează câmpurile editabile.

**Regula culorii consecvente a rutei.** Folosește aceeași culoare pentru indicatorul din listă, linia de pe hartă și opririle numerotate ale rutei selectate.

## Typography

Interfața web folosește IBM Plex Sans Variable. Segoe UI, Arial și familia sans-serif sunt rezervele declarate. Rambursurile, orele și progresul își păstrează alinierea la schimbarea valorilor.

- **Titlu de acces** (2.28rem, 650, 1.18) pe ecranul de autentificare.
- **Titlu de pagină** (1.9rem, 650, 1.18) în dispecerat.
- **Titlu de secțiune** (1.18rem, 650, 1.18) în panouri și dialoguri.
- **Text de bază** (1rem, 400, 1.5) și **etichete de stare** (.82rem, 600, 1.32).
- **Indicator numeric** (1.67rem, 650, 1.04) în banda de indicatori a zilei.

**Regula cifrelor tabulare.** Aliniază cifrele în contoare, tabele, ore și sume cu `font-variant-numeric: tabular-nums`.

## Layout

Spațiul de lucru are un antet fixat la derulare (3.75rem), o navigare laterală (13rem) și un conținut centrat cu lățimea maximă de 106rem. Grilele folosite pentru hartă și controale au un spațiu de 1rem. La 1160px se restrâng navigarea și marginile paginii. La 940px controalele hărții preced harta într-o singură coloană. La 720px navigarea se mută în meniul deschis la cerere, iar indicatorii trec în două coloane. La 430px formularele și totalurile rapoartelor afișează câte un element pe rând.

Curierul lucrează într-o coloană de maximum 42rem. Antetul rămâne la derulare, iar butoanele principale din cardul opririi au înălțimea minimă de 2.75rem. Autentificarea păstrează harta lângă formular la lățime mare, apoi o așază sub acesta la 720px.

## Elevation & Depth

Panourile de lucru folosesc contururi fine pe fundalul albastru-gri. Dialogurile primesc o umbră difuză (`0 18px 54px #14274335`) și un fundal de ecran întunecat (`#1221399f`). Controalele și marcajele hărții folosesc umbre mici pentru lizibilitate peste geografie.

**Regula panourilor plane.** Separă panourile de lucru prin diferențe de ton și contururi de 1 px. Rezervă umbrele de adâncime pentru dialoguri și elemente suprapuse hărții.

## Shapes

Controalele au colțuri de .5rem, panourile de .75rem, iar etichetele de stare de .32rem. Folosește un cerc cu contur alb pentru opririle de pe hartă și un pătrat bleumarin cu colțuri rotunjite pentru depozit. Numerele opririlor din lista curierului au fundal cobalt pal și colțuri de .41rem.

## Components

### Acțiuni și câmpuri

Butonul principal folosește cobalt și text alb. Acțiunea secundară are fond alb și contur. Acțiunea textuală are fond transparent în repaus. Schimbările de fundal, contur și text ale butoanelor folosesc 150ms cu aceeași curbă de accelerare. La preferința de mișcare redusă, tranzițiile sunt dezactivate. Conturul de focalizare standard are 3px și este decalat cu 3px.

Câmpurile folosesc fond alb, contur ferm de 1px și etichetă vizibilă. Căutarea și selectorul de zi evidențiază conturul întregului control la focalizare.

### Navigare, panouri și stări

Navigarea laterală grupează destinațiile cu pictograme și etichete. Destinația curentă combină fundalul cobalt pal cu textul cobalt închis și greutatea 650. Panourile au fond alb, contur de 1px și margine interioară uzuală de 1.1rem pe orizontală. Etichetele de stare combină un punct, un text și o pereche cromatică. Starea conexiunii curierului apare într-un banner, iar salvarea locală și sincronizarea au texte distincte la oprire.

### Traseu și opriri

Linia unei rute are capete rotunjite, grosime de 4.5px și halou alb de 8px. Numărul opririi este afișat în marcajul de pe hartă. Marcajul este un buton etichetat cu adresa. Depozitul este desemnat prin litera D. Păstrează atribuirea geografică accesibilă lângă hartă.

## Do's and Don'ts

- **Do** Păstrează conturul de focalizare cobalt de 3 px și etichetele pentru acțiunile reprezentate doar prin pictograme.
- **Do** Păstrează vizibile numerele opririlor și atribuirea OpenStreetMap și Geofabrik pe harta demonstrativă.
- **Do** Afișează distinct «Salvat pe telefon» și «Sincronizat» când curierul raportează o oprire.
- **Don’t** Folosi doar culoarea ca să comunici starea unei livrări sau a sincronizării.
- **Don’t** Recolora marcajele opririlor independent de traseul selectat.
