import {readFile, writeFile} from 'node:fs/promises';
import {assembleCatalog} from '../dist/catalog-data.mjs';
import {genres, moods, suggestGames} from '../dist/engine.mjs';
import {featureSimilarity, gameSimilarity, genreModeExperience} from '../dist/scoring.mjs';
import {trainTaste} from '../dist/taste.mjs';

const read = async name => JSON.parse(await readFile(new URL('../dist/' + name, import.meta.url), 'utf8'));
const [steam, snapshot] = await Promise.all([read('steam-data.json'), read('bulk-catalog.json')]);
const games = assembleCatalog(steam, snapshot, Number(snapshot.accessedAt.slice(0, 4)));
const labelled = games.filter(game => game.curated && game.moods.length && !game.comingSoon)
  .sort((a,b) => Math.imul(a.id, 0x9e3779b1) - Math.imul(b.id, 0x9e3779b1));
const k = 5;
const folds = 5;
const popularity = (a,b) => (b.rating?.total ?? 0) - (a.rating?.total ?? 0) || a.id - b.id;
const feature = new Map(labelled.map(game => [game.id, genreModeExperience(game)]));
const similarity = (a,b) => featureSimilarity(a,b,feature.get(a.id),feature.get(b.id));
const confusion = () => [[0,0,0],[0,0,0]];
const overall = confusion();

function scores(top, candidates) {
  const dcg = top.reduce((sum, game, i) => sum + Number(game.relevant) / Math.log2(i + 2), 0);
  const hits = top.filter(game => game.relevant).length;
  const positives = candidates.filter(game => game.relevant).length;
  const ideal = Array.from({length:Math.min(k, positives)}, (_,i) => 1 / Math.log2(i + 2))
    .reduce((sum, value) => sum + value, 0);
  return {precision:hits/k, recall:positives ? hits/positives : null, ndcg:ideal ? dcg/ideal : null};
}

function average(items) {
  return Object.fromEntries(['precision','recall','ndcg'].map(metric => {
    const values = items.map(item => item[metric]).filter(value => value !== null);
    return [metric, values.length ? values.reduce((sum,value) => sum + value, 0) / values.length : null];
  }));
}

const modelTrials = [], baselineTrials = [];
let noRelevant = 0;
const byMood = Object.entries(moods).map(([mood,label]) => {
  const matrix = confusion();
  const trials = [], baseline = [];
  for (let fold=0; fold<folds; fold++) {
    const train = labelled.filter((_, i) => i % folds !== fold).slice(0, 60);
    const test = labelled.filter((_, i) => i % folds === fold);
    const predict = trainTaste(train, train.map(game => [game.id,game.moods.includes(mood) ? 1 : -1]), similarity);
    const candidates = test.map(game => ({id:game.id, rating:game.rating, relevant:game.moods.includes(mood), score:predict(game)}));
    for (const candidate of candidates) {
      const actual = Number(candidate.relevant);
      const predicted = candidate.score === null ? 2 : Number(candidate.score > .5);
      matrix[actual][predicted]++;
      overall[actual][predicted]++;
    }
    if (!candidates.some(game => game.relevant)) noRelevant++;
    const ranked = [...candidates].sort((a,b) => (b.score ?? .5) - (a.score ?? .5) || popularity(a,b));
    trials.push(scores(ranked.slice(0,k),candidates));
    baseline.push(scores([...candidates].sort(popularity).slice(0,k),candidates));
  }
  modelTrials.push(...trials);
  baselineTrials.push(...baseline);
  return {mood,label,model:average(trials),baseline:average(baseline),matrix};
});

const filterCheck = {queries:0, eligibleQueries:0, approximateQueries:0, shown:0, violations:0};
for (const age of [7,12,16,99]) for (const free of [false,true]) {
  for (const mode of ['','solo','friends']) for (const hardware of ['any','low']) for (const time of [1,20]) {
    const result = suggestGames(games,{age,free,mode,hardware,time});
    filterCheck.queries++;
    if (result.games.length) filterCheck.eligibleQueries++;
    if (result.approximate) filterCheck.approximateQueries++;
    for (const game of result.games.slice(0,k)) {
      filterCheck.shown++;
      if ((free && !game.free) || (age !== 99 && !(game.age != null && game.age <= age))) {
        filterCheck.violations++;
      }
    }
  }
}

const releasePeriods = [
  ['До 2010',-Infinity,2009], ['2010–2014',2010,2014], ['2015–2019',2015,2019],
  ['2020–2022',2020,2022], ['2023–2024',2023,2024], ['С 2025',2025,Infinity],
];
const genreMatrix = genres.map(genre => games.filter(game => game.genres.includes(genre)))
  .map(matches => genres.map(genre => matches.filter(game => game.genres.includes(genre)).length));
const neighborSample = labelled.slice(0,8).sort((a,b) => popularity(a,b));
const report = {
  dataset:{
    source:snapshot.dataset, accessedAt:snapshot.accessedAt, games:games.length,
    fallbackRows:snapshot.games.length, curated:games.filter(game => game.curated).length,
    genres:genres.map((genre,i) => [genre,genreMatrix[i][i]]),
    releasePeriods:[
      ...releasePeriods.map(([label,from,to]) => [label,games.filter(game => game.releaseYear != null
        && game.releaseYear >= from && game.releaseYear <= to).length]),
      ['Год неизвестен',games.filter(game => game.releaseYear == null).length],
    ],
    prices:[
      ['Бесплатные',games.filter(game => game.free === true).length],
      ['Платные',games.filter(game => game.free === false).length],
      ['Нет данных',games.filter(game => typeof game.free !== 'boolean').length],
    ],
    labels:genres, genreMatrix,
  },
  evaluation:{
    k, folds, examples:labelled.length, queries:modelTrials.length, noRelevant,
    model:average(modelTrials), baseline:average(baselineTrials), confusion:overall, byMood, filterCheck,
    coverage:overall.flatMap(row => row.slice(0,2)).reduce((sum,count) => sum + count, 0) / (labelled.length * byMood.length),
    neighbors:{
      labels:neighborSample.map(game => game.title),
      matrix:neighborSample.map(a => neighborSample.map(b => Math.round(100 * gameSimilarity(a,b)))),
    },
  },
};

const path = new URL('../dist/model-report.json', import.meta.url);
const output = JSON.stringify(report,null,2) + '\n';
if (process.argv.includes('--check')) {
  if ((await readFile(path, 'utf8')).replace(/\r\n/g, '\n') !== output) {
    throw new Error('Model report is outdated. Run npm run evaluate.');
  }
} else await writeFile(path, output);
console.log(JSON.stringify({games:games.length, labelled:labelled.length, ...report.evaluation.model,
  baseline:report.evaluation.baseline, filterCheck},null,2));
