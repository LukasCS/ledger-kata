// The page. It draws one state: from the ledger (live, asked every second) or from a recording of a real run.
const $ = (id) => document.getElementById(id);
const el = (tag, props = {}, ...children) => {
  const node = Object.assign(document.createElement(tag), props);
  for (const child of children) node.append(child);
  return node;
};
const n = (value) => value.toLocaleString('en-US');
const pesos = (value) => `$${n(value)}`;
const signed = (value) => (value === 0 ? '0' : `${value > 0 ? '+' : '−'}${n(Math.abs(value))}`);
let live = false;
let last = null; // the last request sent from the form: {key, from, to, amount}

function drawBooks(audit) {
  const tile = (label, value, verdict, note) => el('div', { className: verdict }, el('dt', { textContent: label }), el('dd', { textContent: value }), el('p', { className: 'soft', textContent: note }));
  const zero = (count) => (count === 0 ? 'good' : 'bad');
  $('tiles').replaceChildren(
    tile('Money in all accounts', audit.moneyOff === 0 ? 'agrees' : `off by ${pesos(Math.abs(audit.moneyOff))}`, zero(audit.moneyOff), `${pesos(audit.moneyNow)} now, ${pesos(audit.moneyAtOpening)} at the start`),
    tile('Keys paid more than once', n(audit.keysPaidTwice), zero(audit.keysPaidTwice), audit.keysPaidTwice ? `${pesos(audit.movedTwice)} moved that nobody asked for` : 'one key, one transfer'),
    tile('Balances against entries', audit.balancesOff + audit.lopsidedTransfers + audit.negativeBalances === 0 ? 'agree' : `${n(audit.balancesOff)} disagree`, zero(audit.balancesOff + audit.lopsidedTransfers + audit.negativeBalances), `${n(audit.negativeBalances)} accounts below zero, ${n(audit.lopsidedTransfers)} transfers whose entries do not add up to zero`),
    tile('Transfers', n(audit.posted + audit.rejected), '', `${n(audit.posted)} carried out, ${n(audit.rejected)} refused for lack of money`),
    tile('Repeated requests', n(audit.replays), '', 'answered from the stored result; nothing moved'));
  Object.assign(document.body.dataset, { clean: String(audit.clean), posted: String(audit.posted), rejected: String(audit.rejected), replays: String(audit.replays), paidTwice: String(audit.keysPaidTwice) });
}

function drawAccounts(accounts) {
  $('accounts').replaceChildren(...accounts.map((account) => {
    const row = el('tr', {}, el('th', { scope: 'row', textContent: account.id }), el('td', { className: 'n', textContent: pesos(account.balance) }), el('td', { className: 'n', textContent: signed(account.balance - account.opening) }));
    row.dataset.account = account.id;
    row.dataset.balance = String(account.balance);
    return row;
  }));
  if (!$('from').options.length) {
    for (const select of [$('from'), $('to')]) select.replaceChildren(...accounts.map((account) => el('option', { value: account.id, textContent: account.id })));
    $('to').selectedIndex = 1;
  }
}

function drawTransfers(recent) {
  $('transfers').replaceChildren(...recent.map((transfer) => {
    const posted = transfer.status === 'POSTED';
    const item = el('li', { className: posted ? 'posted' : 'rejected' },
      el('p', {}, el('strong', { textContent: `${posted ? '✓' : '✗'} ${pesos(transfer.amount)}` }), ` from ${transfer.from} to ${transfer.to}`),
      el('p', { className: 'soft', textContent: `${posted ? 'Carried out' : `Refused: ${transfer.reason}`}${transfer.replays ? `. The same request came ${n(transfer.replays)} more ${transfer.replays === 1 ? 'time' : 'times'}.` : '.'}` }));
    item.dataset.key = transfer.key;
    return item;
  }));
}

function draw(state) {
  drawBooks(state.audit);
  drawAccounts(state.accounts);
  drawTransfers(state.recent);
  for (const control of document.querySelectorAll('#send button, #again, #thirty, #changed')) {
    const needsLast = control.id && control.id !== '';
    control.setAttribute('aria-disabled', String(!live || (needsLast && !last && control.type !== 'submit')));
  }
  for (const input of document.querySelectorAll('#send select, #send input')) input.disabled = !live;
  document.body.dataset.ready = 'yes';
}

async function send(request) {
  const answer = await fetch('api/transfers', { method: 'POST', headers: { 'content-type': 'application/json', 'Idempotency-Key': request.key },
    body: JSON.stringify({ from: request.from, to: request.to, amount: request.amount }) }).catch(() => null);
  if (!answer) return { status: 0, replayed: false, body: { error: 'the ledger did not answer' } };
  return { status: answer.status, replayed: answer.headers.get('Idempotent-Replayed') === 'true', body: await answer.json().catch(() => ({})) };
}

const refresh = () => fetch('api/state').then((answer) => answer.json()).then(draw).catch(() => {});
const say = (text) => { $('said').textContent = text; };
const describe = (answer) => (answer.status === 201 ? 'carried out' : answer.status === 409 ? `refused (${answer.body.reason})` : `refused with ${answer.status}: ${answer.body.error}`);

$('send').addEventListener('submit', async (event) => {
  event.preventDefault();
  if (!live) return;
  const request = { key: `page-${crypto.randomUUID()}`, from: $('from').value, to: $('to').value, amount: Number($('amount').value) };
  const answer = await send(request);
  if (answer.status === 201 || answer.status === 409) last = request;
  $('key').textContent = last ? `Key of the last request: ${last.key}` : '';
  say(`New key. Answer ${answer.status}: ${describe(answer)}.`);
  document.body.dataset.said = 'new';
  refresh();
});
$('again').addEventListener('click', async () => {
  if (!live || !last) return;
  const answer = await send(last);
  say(`Same key again. Answer ${answer.status}, ${answer.replayed ? 'marked as a repeat: the stored answer came back and nothing moved' : 'NOT marked as a repeat: the money moved again'}.`);
  document.body.dataset.said = 'again';
  refresh();
});
$('thirty').addEventListener('click', async () => {
  if (!live) return;
  const request = { key: `page-${crypto.randomUUID()}`, from: $('from').value, to: $('to').value, amount: Number($('amount').value) };
  const answers = await Promise.all(Array.from({ length: 30 }, () => send(request)));
  const first = answers.filter((answer) => !answer.replayed && (answer.status === 201 || answer.status === 409)).length;
  const repeats = answers.filter((answer) => answer.replayed).length;
  if (first) last = request;
  $('key').textContent = last ? `Key of the last request: ${last.key}` : '';
  say(`30 requests with one new key, sent at the same moment: ${first} carried the transfer out, ${repeats} got the stored answer.`);
  document.body.dataset.said = `thirty-${first}-${repeats}`;
  refresh();
});
$('changed').addEventListener('click', async () => {
  if (!live || !last) return;
  const answer = await send({ ...last, amount: last.amount + 1 });
  say(`Same key, but ${pesos(last.amount + 1)} instead of ${pesos(last.amount)}. Answer ${answer.status}: ${answer.body.error ?? describe(answer)}.`);
  document.body.dataset.said = `changed-${answer.status}`;
  refresh();
});

async function proofTable() {
  const proof = await fetch('proof.json').then((answer) => answer.json()).catch(() => null);
  if (!proof) { $('proof-section').hidden = true; return; }
  $('proof-about').textContent = `Measured on ${proof.date}: ${n(proof.threads)} threads sent ${n(proof.transfers)} different transfers between 8 accounts, many of them two or three times at the same moment. Then the audit was read.`;
  const text = { safe: 'safe: the key is claimed first, accounts are locked', naive: 'naive: every request is carried out; balances are read, then written' };
  $('proof').replaceChildren(...proof.runs.map((run) => el('tr', { className: run.clean ? 'exact' : 'wrong' },
    el('th', { scope: 'row', textContent: text[run.mode] }),
    ...[n(run.requests), n(run.transfers), n(run.failed), n(run.keysPaidTwice), pesos(run.movedTwice), signed(run.moneyOff), n(run.balancesOff)].map((value) => el('td', { className: 'n', textContent: value })))));
}

function replay(recording) {
  const frames = recording.frames;
  const end = frames.length - 1;
  let index = 0;
  let playing = !matchMedia('(prefers-reduced-motion: reduce)').matches;
  $('replay').hidden = false;
  $('replay-about').textContent = `A real run, recorded on ${recording.recordedAt.slice(0, 10)}: ${recording.story} The live ledger, where you can send transfers yourself, runs on your own computer (see the link at the bottom).`;
  $('scrub').max = String(end);
  $('length').textContent = String(end);
  const show = () => {
    draw(frames[index].state);
    $('scrub').value = String(index);
    $('clock').textContent = String(index);
    $('scrub').setAttribute('aria-valuetext', `step ${index} of ${end}`);
    $('note').textContent = frames[index].note;
  };
  const button = $('play');
  const label = () => { button.textContent = playing ? 'Pause' : 'Play'; button.setAttribute('aria-pressed', String(playing)); };
  button.addEventListener('click', () => { playing = !playing; label(); });
  $('scrub').addEventListener('input', () => { index = Number($('scrub').value); playing = false; label(); show(); });
  setInterval(() => { if (playing) { index = index >= end ? 0 : index + 1; show(); } }, recording.playEveryMs ?? 2600);
  label();
  show();
}

async function begin() {
  proofTable();
  const first = await fetch('api/state').then((answer) => (answer.ok ? answer.json() : null)).catch(() => null);
  if (first && first.audit) {
    live = true;
    $('mode').textContent = `Live: this ledger runs on this computer right now, in ${first.mode} mode${first.mode === 'naive' ? ' (every request is carried out, also a repeated one)' : ''}.`;
    draw(first);
    setInterval(refresh, 1000);
  } else {
    $('mode').textContent = 'Recording: this page has no ledger behind it, so it plays back a real run.';
    replay(await fetch('recording.json').then((answer) => answer.json()));
  }
  document.body.dataset.mode = live ? 'live' : 'recording';
}

begin();
