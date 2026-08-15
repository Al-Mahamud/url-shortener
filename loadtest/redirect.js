// Redirect hot-path load test.
//
// Run with k6 in Docker so nothing needs installing:
//
//   docker run --rm -i -e MODE=hot   grafana/k6 run - < loadtest/redirect.js
//   docker run --rm -i -e MODE=spread grafana/k6 run - < loadtest/redirect.js
//   docker run --rm -i -e MODE=flood  grafana/k6 run - < loadtest/redirect.js
//
// MODE decides which question the run answers:
//
//   hot    — every VU requests the SAME code. This is the cache's best case and the shape
//            real traffic actually has (a few links get almost all the clicks). From Phase 3
//            on, this run should touch the database once in total.
//
//   spread — VUs pick uniformly at random from many codes. The cache's worst realistic case:
//            a working set that does not fit neatly in one hot key.
//
//   flood  — VUs request DISTINCT random codes that do not exist. The attack that defeats
//            negative caching entirely: every request is a new key, so nothing is ever asked
//            for twice, so the cache never gets a chance to help. Measured at 100%
//            database penetration WITH negative caching fully working. Only the Bloom
//            filter stops this one.
//
//   repeat  — VUs request the SAME nonexistent code over and over. This is what negative
//            caching is actually for: a deleted link still being shared, a broken href on a
//            popular page. Contrast with `flood` to see that "add a cache" is not a defence
//            in itself — it is a defence against repetition, and an attacker chooses not to
//            repeat.

import http from 'k6/http';
import { check } from 'k6';
import { Counter } from 'k6/metrics';

// Docker Desktop maps the host under this name; the app runs outside the container.
const BASE = __ENV.BASE || 'http://host.docker.internal:8080';
const MODE = __ENV.MODE || 'hot';
const LINKS = parseInt(__ENV.LINKS || '200', 10);

const redirects = new Counter('redirects_ok');
const notFound = new Counter('redirects_404');

export const options = {
  scenarios: {
    load: {
      executor: 'constant-vus',
      vus: parseInt(__ENV.VUS || '50', 10),
      duration: __ENV.DURATION || '30s',
    },
  },
  // Do not follow the 302 — we are measuring OUR latency, not example.com's.
  maxRedirects: 0,
  thresholds: {
    // Deliberately not set as pass/fail gates. Phase 1 is SUPPOSED to be slow; a red
    // threshold there would be noise, not information. These exist so the summary prints
    // the percentiles we care about.
    'http_req_duration{expected_response:true}': ['p(99)<10000'],
  },
};

// setup() runs once, before the VUs start. Creating the links here keeps link creation out
// of the measured window — otherwise we would be timing POSTs and GETs together and the
// percentiles would mean nothing.
export function setup() {
  const codes = [];
  for (let i = 0; i < LINKS; i++) {
    const res = http.post(
      `${BASE}/api/v1/links`,
      JSON.stringify({ url: `https://example.com/target/${i}?ts=${Date.now()}` }),
      { headers: { 'Content-Type': 'application/json' } },
    );
    if (res.status === 201) {
      codes.push(res.json('code'));
    } else {
      console.error(`seed failed: ${res.status} ${res.body}`);
    }
  }
  console.log(`seeded ${codes.length} links, mode=${MODE}`);
  return { codes };
}

export default function (data) {
  let code;
  if (MODE === 'flood') {
    // Well-formed but almost certainly nonexistent, and DIFFERENT every time. This is what
    // an attacker sends, and it is specifically chosen to make caching useless.
    code = randomCode(7);
  } else if (MODE === 'repeat') {
    // One fixed nonexistent code. Negative caching handles this completely.
    code = 'ZZZZZZZ';
  } else if (MODE === 'spread') {
    code = data.codes[Math.floor(Math.random() * data.codes.length)];
  } else {
    code = data.codes[0];
  }

  const res = http.get(`${BASE}/${code}`, { redirects: 0 });

  if (MODE === 'flood' || MODE === 'repeat') {
    check(res, { 'is 404': (r) => r.status === 404 });
    notFound.add(1);
  } else {
    check(res, {
      'is 302': (r) => r.status === 302,
      'has location': (r) => !!r.headers['Location'],
    });
    redirects.add(1);
  }
}

const ALPHABET = '0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz';

function randomCode(len) {
  let s = '';
  for (let i = 0; i < len; i++) {
    s += ALPHABET[Math.floor(Math.random() * ALPHABET.length)];
  }
  return s;
}
