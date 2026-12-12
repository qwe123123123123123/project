const accountsKey = 'nextplay-local-accounts-v1';
const legacyKey = 'nextplay-profile-v1';
const demos = [
  {id:'demo-story', name:'Демо · Сюжет', mood:'story', genres:['RPG','Приключения'], taste:{292030:1,1086940:1,730:-1}},
  {id:'demo-coop', name:'Демо · Кооператив', mood:'social', genres:['Песочница'], taste:{620:1,105600:1,367520:-1}},
];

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
      && (/^local-[0-9a-f-]{36}$/.test(id) || demos.some(demo => demo.id === id))))];
    if (local.ids.includes(saved.active)) local.active = saved.active;
  }

  function load(id) {
    if (cache.has(id)) return cache.get(id);
    const blank = fresh();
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
    get available() { return available; },
    get hasDemos() { return demos.every(demo => local.ids.includes(demo.id)); },
    list() { return ['guest', ...local.ids].map(id => ({id, name:load(id).name})); },
    save(profile) { cache.set(key, profile); return write(storedKey(key), profile); },
    switchLocal,
    create(name) {
      const id = 'local-' + crypto.randomUUID();
      const profile = {...fresh(), name};
      cache.set(id, profile);
      write(storedKey(id), profile);
      local.ids.push(id);
      return switchLocal(id);
    },
    addDemos() {
      for (const demo of demos) {
        if (local.ids.includes(demo.id)) continue;
        const blank = fresh();
        const profile = {...blank, name:demo.name, taste:{...demo.taste},
          prefs:{...blank.prefs, mood:demo.mood, genres:[...demo.genres], mode:demo.mood==='social' ? 'friends' : ''}};
        cache.set(demo.id, profile);
        write(storedKey(demo.id), profile);
        local.ids.push(demo.id);
      }
      return switchLocal(demos[0].id);
    },
    connect(steamId) {
      if (!/^[0-9]{17}$/.test(steamId)) return null;
      key = 'steam-' + steamId;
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

export function accountsPanel({profileStore, steam, esc, icon}) {
  const activeSteam = Boolean(steam.steamId);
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
  return '<section class="panel accounts-panel"><div class="account-list"><h2>Профили</h2>'
    + '<ul class="profile-options">' + localRows + '</ul>'
    + '<form id="new-profile-form" class="new-profile-form"><label class="field">Имя нового профиля'
    + '<input name="name" maxlength="32" required></label><button class="btn small">Создать</button></form>'
    + (profileStore.hasDemos ? '' : '<button type="button" class="text-button" data-action="demo-profiles">Добавить два демо-профиля</button>') + '</div>'
    + '<div class="steam-account"><h2>Steam</h2>' + steamActions
    + '<p class="info-note">Коллекции, оценки и анкеты профилей хранятся в этом браузере.</p></div></section>';
}
