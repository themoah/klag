import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { spawnSync } from 'node:child_process';
import { test } from 'node:test';

const root = new URL('../../', import.meta.url);
const dashboard = JSON.parse(readFileSync(new URL('dashboard/datadog-dashboard.json', root), 'utf8'));
const docs = [
  readFileSync(new URL('dashboard/README.md', root), 'utf8'),
  readFileSync(new URL('website/src/content/docs/integrations/datadog.md', root), 'utf8'),
];
const widgets = Object.fromEntries(dashboard.widgets.map(({ id, definition }) => [id, definition]));
const query = id => widgets[id].requests[0].q;

test('seven widgets retain supported full-tag template variables', () => {
  assert.equal(dashboard.widgets.length, 7);
  assert.equal(new Set(dashboard.widgets.map(w => w.id)).size, 7);
  assert.deepEqual(dashboard.template_variables.map(v => [v.name, v.prefix, v.default]), [
    ['cluster_name', 'cluster_name', '*'], ['consumer_group', 'consumer_group', '*'], ['topic', 'topic', '*'],
  ]);
  for (let n = 1; n <= 7; n++) {
    assert.match(query(n), /\$cluster_name\b/);
    assert.doesNotMatch(query(n), /top_k\(/);
    // For an unnamed cluster, removal leaves a complete scope, not a dangling comma.
    const untagged = query(n).replace('$cluster_name,', '');
    assert.doesNotMatch(untagged, /\{,|\$cluster_name\b/);
  }
  assert.doesNotMatch(query(3), /\$topic\b/);
  assert.doesNotMatch(query(7), /\$consumer_group\b/);
  for (const doc of docs) {
    assert.match(doc, /unnamed single.cluster/i);
    assert.match(doc, /datadog-dashboard-single-cluster\.json/);
  }
});

test('unnamed-cluster variant is identical except for cluster filtering and metadata', () => {
  const single = JSON.parse(readFileSync(new URL('dashboard/datadog-dashboard-single-cluster.json', root), 'utf8'));
  const expected = structuredClone(dashboard);
  expected.title = 'Klag — Kafka Lag Monitoring (single unnamed cluster)';
  expected.description += ' Single-cluster variant: cluster filtering is omitted for an unnamed Kafka cluster.';
  expected.template_variables = expected.template_variables.filter(v => v.name !== 'cluster_name');
  for (const preset of expected.template_variable_presets) {
    preset.name = 'All groups, all topics';
    preset.template_variables = preset.template_variables.filter(v => v.name !== 'cluster_name');
  }
  for (const widget of expected.widgets) {
    for (const request of widget.definition.requests) request.q = request.q.replace('$cluster_name,', '');
  }
  assert.deepEqual(single, expected);
  assert.deepEqual(single.template_variables.map(v => v.name), ['consumer_group','topic']);
  assert.ok(single.widgets.every(w => !w.definition.requests[0].q.includes('$cluster_name')));
});

test('velocity sums the selected per-topic rates at natural scale', () => {
  assert.match(query(2), /sum:klag\.consumer\.lag\.velocity\{\$cluster_name,\$consumer_group,\$topic\} by \{consumer_group\}\) \/ 100/);
  const samples = [{ topic: 'A', raw: 10000 }, { topic: 'B', raw: -10000 }];
  const expected = topic => samples.filter(s => topic === '*' || s.topic === topic).reduce((sum,s) => sum+s.raw,0)/100;
  assert.equal(expected('*'),0);
  assert.equal(expected('A'),100);
  assert.equal(expected('B'),-100);
});

test('retention uses only topic rollups and maximum in space and time', () => {
  assert.match(query(6), /max:klag\.consumer\.lag\.retention_percent\{[^}]*!partition:\*\} by \{consumer_group,topic\}\.rollup\(max\)\) \/ 100/);
  assert.deepEqual(widgets[6].markers.map(m => m.value), ['y = 100','y = 50']);
  const sample = [{ raw: 10000 }, { partition: '0', raw: 10000 }, ...Array.from({length:9},(_,i)=>({partition:String(i+1),raw:0}))];
  const topicRollups = sample.filter(row => row.partition === undefined);
  assert.equal(Math.max(...topicRollups.map(row=>row.raw))/100,100);
  assert.ok(sample.reduce((s,row)=>s+row.raw,0)/sample.length/100 < 50);
});

test('state history identifies state tags; rankings and staleness markers are honest', () => {
  assert.equal(widgets[3].type, 'timeseries');
  assert.match(query(3), /max:klag\.consumer\.group\.state.*by \{consumer_group,state\}/);
  assert.match(widgets[3].title, /transition count/);
  assert.match(query(5), /^top\(max:klag\.hot_partition\.lag.*20, 'last', 'desc'\)$/);
  assert.deepEqual(widgets[4].markers.map(m => m.value), ['y = 300','y = 900']);
  assert.match(widgets[7].title, /Missing In-Sync Replicas/);
});

function example(doc) {
  const match = doc.match(/\x60\x60\x60bash\n(\(\n  set \+x[\s\S]+?)\n\x60\x60\x60/);
  assert.ok(match, 'provisioning example exists');
  return match[1];
}

function simulate(doc, overrides = {}) {
  // No real network: curl is an in-process shell function. Synthetic keys only.
  const mock = 'curl() { printf "ARGV\\n"; printf "%s\\n" "$@"; printf "STDIN\\n"; cat; }\n';
  return spawnSync('bash', ['-c', mock + example(doc)], {
    encoding: 'utf8',
    env: { PATH: process.env.PATH, DD_API_KEY:'synthetic-api', DD_APP_KEY:'synthetic-app', ...overrides },
  });
}

test('both provisioning snippets create once or update by ID and hide synthetic keys from argv', () => {
  assert.equal(example(docs[0]), example(docs[1]));
  for (const doc of docs) {
    assert.match(doc, /Configure → Import dashboard JSON/);
    assert.match(doc, /timed-out POST may have succeeded/);
    for (const [overrides, method, url] of [
      [{},'POST','https://api.datadoghq.com/api/v1/dashboard'],
      [{DD_SITE:'datadoghq.eu',DD_DASHBOARD_ID:'abc-def-ghi',DD_DASHBOARD_FILE:'dashboard/datadog-dashboard-single-cluster.json'},'PUT','https://api.datadoghq.eu/api/v1/dashboard/abc-def-ghi'],
    ]) {
      const result=simulate(doc,overrides);
      assert.equal(result.status,0,result.stderr);
      const [argv,stdin]=result.stdout.split('STDIN\n');
      assert.ok(argv.includes('\n'+method+'\n'));
      assert.ok(argv.includes('\n'+url+'\n'));
      assert.ok(argv.includes('\n--config\n-\n'));
      assert.ok(argv.includes('\n@'+(overrides.DD_DASHBOARD_FILE ?? 'dashboard/datadog-dashboard.json')+'\n'));
      assert.doesNotMatch(argv,/synthetic-(?:api|app)/);
      assert.match(stdin,/header = "DD-API-KEY: synthetic-api"/);
      assert.match(stdin,/header = "DD-APPLICATION-KEY: synthetic-app"/);
    }
  }
});

test('provisioning snippets refuse invalid sites, missing keys, and invalid IDs before curl', () => {
  for (const doc of docs) {
    for (const overrides of [{DD_SITE:'not-datadog.invalid'}, {DD_API_KEY:''}, {DD_DASHBOARD_ID:'../another'}, {DD_DASHBOARD_FILE:'../../private.txt'}]) {
      const result=simulate(doc,overrides);
      assert.notEqual(result.status,0);
      assert.doesNotMatch(result.stdout,/ARGV/);
    }
  }
});
