const percent = value => value == null ? '—' : new Intl.NumberFormat('ru-RU', {
  style:'percent', maximumFractionDigits:1,
}).format(value);

function bars(title, rows, esc) {
  const max = Math.max(1,...rows.map(([,value]) => value));
  return `<section class="panel dataset-bars"><h2>${title}</h2><ul>
    ${rows.map(([label,value]) => `<li><span>${esc(label)}</span><strong>${value.toLocaleString('ru-RU')}</strong><span class="chart-track" aria-hidden="true"><i style="width:${100 * value / max}%"></i></span></li>`).join('')}
  </ul></section>`;
}

function matrix(title, rowLabels, columnLabels, rows, esc, usePercent = false) {
  const max = Math.max(1,...rows.flat());
  return `<section class="panel matrix-panel"><h2>${title}</h2><div class="matrix-scroll" tabindex="0" role="region" aria-label="${title}">
    <table><thead><tr><th scope="col">Строка / столбец</th>${columnLabels.map(label => `<th scope="col">${esc(label)}</th>`).join('')}</tr></thead>
      <tbody>${rows.map((row,i) => `<tr><th scope="row">${esc(rowLabels[i])}</th>${row.map(value =>
        `<td style="--cell-strength:${value ? .06 + value/max*.32 : 0}">${value}${usePercent ? '%' : ''}</td>`
      ).join('')}</tr>`).join('')}</tbody></table></div></section>`;
}

export function reportMarkup({dataset, evaluation}, esc) {
  const {model,baseline,filterCheck,examples,k,folds,queries} = evaluation;
  const numbers = [['Precision@5',model.precision,baseline.precision],['Recall@5',model.recall,baseline.recall],
    ['NDCG@5',model.ndcg,baseline.ndcg]];
  return `<div class="page-head"><h1>Датасет и модель</h1><p>${dataset.games.toLocaleString('ru-RU')} игр в рабочем каталоге. ${examples} игр с редакционными метками в проверке KNN.</p></div>
    <section class="panel report-summary"><h2>Проверка рекомендаций</h2>
      <p>KNN сравнивается с сортировкой по числу отзывов Steam. В ${folds} разбиениях оцениваем до ${k} первых игр для каждого из пяти настроений.</p>
      <div class="matrix-scroll" tabindex="0" role="region" aria-label="Таблица метрик">
      <table><thead><tr><th scope="col">Метрика</th><th scope="col">KNN</th><th scope="col">По числу отзывов</th></tr></thead>
        <tbody>${numbers.map(([label,a,b]) => `<tr><th scope="row">${label}</th><td>${percent(a)}</td><td>${percent(b)}</td></tr>`).join('')}</tbody></table></div>
      <p>Покрытие предсказаний — ${percent(evaluation.coverage)}. Проверено ${filterCheck.shown} рекомендаций в ${filterCheck.queries} сценариях фильтрации, нарушений цены и возраста — ${filterCheck.violations}.</p>
      <p class="info-note">В ${queries} тестовых подборках эталоном служат редакционные метки, а в признаках KNN используются жанры и режимы. Метрики показывают, насколько модель воспроизводит эти метки.</p>
      <details class="metric-breakdown"><summary>Результаты по настроениям</summary>
        <div class="matrix-scroll" tabindex="0" role="region" aria-label="Метрики по настроениям"><table><thead><tr><th>Настроение</th><th>Precision@5</th><th>Recall@5</th><th>NDCG@5</th></tr></thead>
        <tbody>${evaluation.byMood.map(item => `<tr><th scope="row">${esc(item.label)}</th><td>${percent(item.model.precision)}</td><td>${percent(item.model.recall)}</td><td>${percent(item.model.ndcg)}</td></tr>`).join('')}</tbody></table></div>
      </details>
    </section>
    <div class="dataset-charts">
      ${bars('Игры по жанрам',dataset.genres,esc)}
      ${bars('Годы выпуска',dataset.releasePeriods,esc)}
      ${bars('Бесплатные и платные игры',dataset.prices,esc)}
    </div>
    ${matrix('Матрица ошибок KNN',['Фактически нет метки','Фактически есть метка'],['Модель: нет','Модель: есть','Без прогноза'],evaluation.confusion,esc)}
    ${matrix('Матрица пересечений жанров',dataset.labels,dataset.labels,dataset.genreMatrix,esc)}
    ${matrix('Матрица похожести игр',evaluation.neighbors.labels,evaluation.neighbors.labels,evaluation.neighbors.matrix,esc,true)}
    <p class="info-note">Исходные значения и разрезы доступны в <a href="./model-report.json" download>отчёте JSON</a>.</p>`;
}
