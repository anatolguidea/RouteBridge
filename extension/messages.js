const russian=new Map([
  ['Import RouteBridge','Импорт в RouteBridge'],
  ['Citește tabelele afișate','Прочитать видимые таблицы'],
  ['Import pregătit','Импорт подготовлен'],
  ['În fila RouteBridge deschide „Importă livrări”, apoi redeschide extensia și trimite lotul pentru previzualizare.',
    'На вкладке RouteBridge откройте «Импорт доставок», затем снова откройте расширение и отправьте пакет на проверку.'],
  ['Trimite în fila activă','Отправить в активную вкладку'],
  ['Deschide RouteBridge','Открыть RouteBridge'],
  ['Renunță la lot','Удалить пакет'],
  ['Tabel','Таблица'],
  ['Grilă','Таблица с прокруткой'],
  ['Câmpuri opționale','Необязательные поля'],
  ['Coloanele tabelului s-au schimbat. Verifică maparea înainte de a continua.',
    'Столбцы таблицы изменились. Проверьте сопоставление перед продолжением.'],
  ['Confirm maparea după această schimbare','Подтверждаю новое сопоставление'],
  ['Primele rânduri din tabel','Первые строки таблицы'],
  ['Codul de asociere al sursei','Код привязки источника'],
  ['Copiază codul din Conexiuni, din profilul sursei configurate pentru această pagină.',
    'Скопируйте код из профиля источника, настроенного для этой страницы в разделе «Подключения».'],
  ['Adresa instalației RouteBridge','Адрес RouteBridge'],
  ['Pregătește importul','Подготовить импорт'],
  ['Descarcă CSV','Скачать CSV'],
  ['Identificator stabil','Постоянный идентификатор'],
  ['Cheia livrării','Ключ доставки'],
  ['Adresă de livrare','Адрес доставки'],
  ['Data (AAAA-LL-ZZ)','Дата (ГГГГ-ММ-ДД)'],
  ['Greutate în grame','Вес в граммах'],
  ['Destinatar','Получатель'],
  ['Telefon','Телефон'],
  ['Început interval','Начало интервала'],
  ['Sfârșit interval','Конец интервала'],
  ['Ramburs în unități minore','Наложенный платёж в минимальных единицах'],
  ['Selectează','Выберите'],
  ['Se citesc tabelele vizibile…','Читаем видимые таблицы…'],
  ['Deschide pagina cu lista de comenzi.','Откройте страницу со списком заказов.'],
  ['Nu am găsit tabele sau grile cu antet și rânduri aliniate.','Не найдены таблицы с заголовками и совпадающими столбцами.'],
  ['Pagina conține cadre încorporate. Deschide lista direct sau folosește exportul CRM.',
    'На странице есть встроенные окна. Откройте список напрямую или воспользуйтесь экспортом из CRM.'],
  ['Lotul a expirat. Pregătește-l din nou.','Пакет устарел. Подготовьте его заново.'],
  ['Pregătește lotul din nou folosind codul de asociere al sursei.','Подготовьте пакет заново с кодом привязки источника.'],
  ['Lotul pregătit a fost eliminat.','Подготовленный пакет удалён.'],
  ['Deschide instalația RouteBridge indicată pentru acest lot.','Откройте RouteBridge по адресу, указанному для этого пакета.'],
  ['Deschide „Importă livrări” în firma corectă și încearcă din nou.',
    'Откройте «Импорт доставок» в нужной компании и повторите попытку.'],
  ['Dialogul are deja un fișier. Deschide un import nou pentru lotul din extensie.',
    'В окне уже выбран файл. Откройте новый импорт для пакета из расширения.'],
  ['Se verifică sursa în RouteBridge…','Проверяем источник в RouteBridge…'],
  ['RouteBridge nu a răspuns la timp. Lotul rămâne pregătit. Încearcă din nou.',
    'RouteBridge не ответил вовремя. Пакет сохранён. Повторите попытку.'],
  ['Sursa asociată nu este activă în firma curentă. Alege firma corectă sau verifică sursa în Conexiuni.',
    'Привязанный источник недоступен в текущей компании. Выберите нужную компанию или проверьте источник в подключениях.'],
  ['Nu am putut verifica sursa. Încearcă din nou.','Не удалось проверить источник. Повторите попытку.'],
  ['Lotul este în fila RouteBridge. Previzualizează și confirmă importul acolo.','Пакет передан в RouteBridge. Проверьте и подтвердите импорт там.'],
  ['Confirmă maparea modificată.','Подтвердите новое сопоставление.'],
  ['Pagina sursă s-a schimbat. Citește tabelul din nou.','Исходная страница изменилась. Прочитайте таблицу заново.'],
  ['Tabelul s-a schimbat după previzualizare. Citește-l din nou înainte de import.','Таблица изменилась. Прочитайте её заново перед импортом.'],
  ['Trimite sau elimină lotul pregătit înainte de a crea altul.','Отправьте или удалите текущий пакет перед созданием нового.'],
  ['CSV descărcat. Încarcă-l în RouteBridge pentru raportul pe rânduri.','CSV скачан. Загрузите его в RouteBridge, чтобы проверить строки.'],
  ['Selectează toate câmpurile obligatorii.','Выберите все обязательные поля.'],
  ['Maparea indică o coloană care nu mai există. Citește tabelul din nou.','Столбец сопоставления исчез. Прочитайте таблицу заново.'],
  ['Alege coloane diferite pentru câmpurile mapate.','Выберите разные столбцы для полей.'],
  ['Verifică ID-urile și cheile de livrare. Fiecare pereche trebuie să fie completă, validă și unică.',
    'Проверьте ID и ключи доставки. Каждая пара должна быть заполнена, допустима и уникальна.'],
  ['Introdu adresa HTTPS a instalației RouteBridge, fără cale sau parametri.','Введите HTTPS-адрес RouteBridge без пути и параметров.'],
  ['Copiază codul de asociere din profilul sursei, în Conexiuni.','Скопируйте код привязки из профиля источника в разделе «Подключения».'],
  ['Selecția depășește 5 MiB. Împarte importul în loturi mai mici.','Выборка больше 5 МиБ. Разделите импорт на пакеты.'],
  ['Acoperire parțială','Частичный охват'],
  ['Acoperire totală necunoscută','Полнота выборки неизвестна'],
])
export const locale=chrome.i18n.getUILanguage().split('-')[0]==='ru'?'ru':'ro'
export const t=text=>locale==='ru'?russian.get(text)||text:text
export function localizeMarkup() {
  document.documentElement.lang=locale
  const walker=document.createTreeWalker(document.body,NodeFilter.SHOW_TEXT)
  for(let text=walker.nextNode();text;text=walker.nextNode()){
    if(text.parentElement.closest('script,style'))continue
    const phrase=text.data.trim()
    if(phrase)text.data=text.data.replace(phrase,t(phrase))
  }
  for(const element of document.querySelectorAll('[aria-label]')){
    element.setAttribute('aria-label',t(element.getAttribute('aria-label')))
  }
}
