const accountsKey = 'nextplay-local-accounts-v1';
const legacyKey = 'nextplay-profile-v1';
const demos = [
  {id:'demo-story', label:'Сюжет', note:'Ролевые игры и приключения в одиночку', icon:'book-open',
    prefs:{mood:'story',genres:['RPG','Приключения'],mode:'solo'}, taste:{292030:1,1086940:1,730:-1}},
  {id:'demo-coop', label:'Кооператив', note:'Песочницы и головоломки с друзьями', icon:'users',
    prefs:{mood:'social',genres:['Песочница','Головоломка'],mode:'friends'}, taste:{620:1,105600:1,367520:-1}},
  {id:'demo-relax', label:'Отдых', note:'Уютные симуляторы и короткие сессии', icon:'leaf',
    prefs:{mood:'relax',genres:['Симулятор','Песочница'],mode:'solo',time:30}, taste:{413150:1,1868140:1,1245620:-1}},
  {id:'demo-challenge', label:'Вызов', note:'Сложный экшен и рогалики', icon:'swords',
    prefs:{mood:'challenge',genres:['Экшен'],mode:'solo'}, taste:{1245620:1,1145360:1,367520:1,413150:-1}},
];
const demoById = new Map(demos.map(demo => [demo.id, demo]));

export function profiles(storage, fresh) {
  let local = {active:'guest', ids:[]};
  let key = 'guest';
  let available = true;
  const cache = new Map();
  const storedKey = id => id === 'guest' ? legacyKey : legacyKey + ':' + id;

  function read(name) {
    try { return JSON.parse(storage.getItem(name)); }
    catch { available = false; return null; }
  }

  function write(name, value) {
    try { storage.setItem(name, JSON.stringify(value)); return true; }
    catch { available = false; return false; }
  }

  const saved = read(accountsKey);
  if (saved && Array.isArray(saved.ids)) {
    local.ids = [...new Set(saved.ids.filter(id => typeof id === 'string'
      && /^local-[0-9a-f-]{36}$/.test(id)))];
    if (local.ids.includes(saved.active)) local.active = saved.active;
  }

  function load(id) {
    if (cache.has(id)) return cache.get(id);
    const blank = fresh();
    const demo = demoById.get(id);
    if (demo) {
      blank.name = 'Демо · ' + demo.label;
      blank.bio = demo.note;
      blank.taste = {...demo.taste};
      blank.prefs = {...blank.prefs, ...demo.prefs, genres:[...demo.prefs.genres]};
    }
    if (id.startsWith('google-')) blank.name = 'Игрок Google';
    const savedProfile = read(storedKey(id));
    const profile = savedProfile && typeof savedProfile.name === 'string' && savedProfile.name.trim()
      ? {...blank, ...savedProfile, prefs:{...blank.prefs, ...savedProfile.prefs}}
      : blank;
    cache.set(id, profile);
    return profile;
  }

  function switchLocal(id) {
    if (id !== 'guest' && !local.ids.includes(id)) return null;
    key = id;
    local.active = id;
    write(accountsKey, local);
    return load(key);
  }

  key = local.active;
  return {
    get current() { return load(key); },
    get id() { return key; },
    get isDemo() { return demoById.has(key); },
    get available() { return available; },
    list() { return ['guest', ...local.ids].map(id => ({id, name:load(id).name})); },
    save(profile) { cache.set(key, profile); return write(storedKey(key), profile); },
    switchLocal,
    previewDemo(id) {
      if (!demoById.has(id)) return null;
      key = id;
      return load(id);
    },
    create(name) {
      const id = 'local-' + crypto.randomUUID();
      const profile = {...fresh(), name};
      cache.set(id, profile);
      write(storedKey(id), profile);
      local.ids.push(id);
      return switchLocal(id);
    },
    connect(steamId) {
      if (!/^[0-9]{17}$/.test(steamId)) return null;
      key = 'steam-' + steamId;
      return load(key);
    },
    connectGoogle(subject) {
      if (!/^[0-9a-f]{64}$/.test(subject)) return null;
      key = 'google-' + subject;
      return load(key);
    },
    disconnect() { return switchLocal(local.active); },
  };
}

export async function steamRequest(action, options = {}) {
  const response = await fetch('/api/steam/' + action, {
    cache:'no-store', signal:AbortSignal.timeout(12000), ...options,
  });
  if (!response.ok) {
    const details = await response.json().catch(() => ({}));
    throw new Error(details.error || 'steam_unavailable');
  }
  return response.json();
}

export async function googleRequest(action, options = {}) {
  const response = await fetch('/api/google/' + action, {
    cache:'no-store', signal:AbortSignal.timeout(8000), ...options,
  });
  if (!response.ok) throw new Error('google_unavailable');
  return response.json();
}

export function demoPanel(profileStore, icon) {
  return `<section class="panel demo-panel" aria-labelledby="demo-title"><div class="demo-title">
    <h2 id="demo-title">Попробуй разные подборки</h2><p>Выбери демо-профиль, чтобы увидеть его рекомендации.</p>
    ${profileStore.isDemo ? '<button type="button" class="text-button" data-action="exit-demo">Вернуться к моему профилю</button>' : ''}</div>
    <div class="demo-choices">${demos.map(demo => `<button type="button" class="demo-choice" data-demo-id="${demo.id}" aria-pressed="${profileStore.id === demo.id}">
      ${icon(demo.icon)}<span><strong>${demo.label}</strong><small>${demo.note}</small></span></button>`).join('')}</div></section>`;
}

const googleMessages = {
  cancel:'Вход отменён. Попробуй снова, когда будешь готов.',
  state:'Подтверждение входа истекло или открыто в другой вкладке. Начни вход заново в этой вкладке.',
  expired:'Google отклонил код входа. Нажми «Войти через Google» и выбери аккаунт снова.',
  configuration:'Google отклонил настройки входа NextPlay. Требуется проверка OAuth-клиента.',
  unavailable:'Google временно недоступен. Попробуй снова через минуту.',
  session:'Вход подтверждён, но браузер не сохранил сессию. Разреши хранение данных для NextPlay и повтори вход.',
  identity:'NextPlay не смог проверить ответ Google. Попробуй войти ещё раз.',
  rejected:'Google не завершил вход. Попробуй снова.',
  error:'Google не завершил вход. Попробуй снова.',
};

export function accountsPanel({profileStore, steam, google, googleStatus, esc, icon}) {
  const activeSteam = Boolean(steam.steamId);
  const activeGoogle = profileStore.id.startsWith('google-');
  const localRows = profileStore.list().map(({id, name}) => {
    const selected = id === profileStore.id;
    return '<li><button type="button" class="profile-option" data-profile-id="' + id + '"'
      + (selected ? ' aria-current="true"' : '') + '><span class="profile-initial">'
      + esc(name.charAt(0).toUpperCase()) + '</span><span>' + esc(name)
      + (id === 'guest' ? '<small>Гостевой профиль</small>' : '')
      + '</span>' + (selected ? '<small class="profile-active">Выбран</small>' : icon('arrow-up-right')) + '</button></li>';
  }).join('');
  let steamActions;
  if (activeSteam) {
    steamActions = '<p>Steam подключён · …' + esc(steam.steamId.slice(-6)) + '</p>'
      + '<div class="inline-actions"><button class="btn small" data-action="steam-library"'
      + (steam.libraryAvailable ? '' : ' disabled') + '>Импортировать библиотеку</button>'
      + '<button class="btn small" data-action="steam-logout">Выйти из Steam</button></div>'
      + (steam.libraryAvailable ? '' : '<p class="info-note">Для импорта нужен ключ Steam Web API на сервере.</p>');
  } else if (steam.available) {
    steamActions = '<a class="btn primary" href="/api/steam/login">Войти через Steam ' + icon('arrow-up-right') + '</a>';
  } else {
    steamActions = '<p>Вход через Steam доступен в версии с Java-сервером.</p>'
      + '<button class="btn small" data-action="import">Импортировать файлы или список игр</button>';
  }
  const googleActions = google.subject
    ? '<p class="account-connected">' + icon('check') + ' Аккаунт Google подключён</p><button class="btn small" data-action="google-logout">Выйти из Google</button>'
    : google.available
      ? '<a class="btn primary" href="/api/google/login">Войти через Google ' + icon('arrow-up-right') + '</a><p class="info-note">При первом входе создаётся профиль.</p>'
      : '<p class="info-note">Вход станет доступен после настройки Google.</p>';
  const signedRow = activeGoogle ? '<li><div class="profile-option profile-signed-in" aria-current="true"><span class="profile-initial">'
    + esc(profileStore.current.name.charAt(0).toUpperCase()) + '</span><span>' + esc(profileStore.current.name)
    + '<small>Профиль Google</small></span><small class="profile-active">Выбран</small></div></li>' : '';
  const notice = Object.hasOwn(googleMessages, googleStatus)
    ? '<p class="account-notice" role="status">' + googleMessages[googleStatus] + '</p>' : '';
  return '<section class="panel accounts-panel"><div class="account-list"><h2>Профили</h2>'
    + '<ul class="profile-options">' + signedRow + localRows + '</ul>'
    + '<form id="new-profile-form" class="new-profile-form"><label class="field">Имя нового профиля'
    + '<input name="name" maxlength="32" required></label><button class="btn small">Создать</button></form>'
    + '</div><div class="steam-account"><section><h2>Google</h2>' + googleActions + notice + '</section><section><h2>Steam</h2>' + steamActions + '</section>'
    + '<p class="info-note">Коллекции, оценки и анкеты профилей хранятся в этом браузере.</p></div></section>';
}
