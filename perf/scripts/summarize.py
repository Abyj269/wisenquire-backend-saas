"""Phase 0.5: turns one run folder (perf/results/<RUN_ID>) into Markdown tables for the baseline report.

    python perf/scripts/summarize.py perf/results/<RUN_ID> > summary.md

Per scenario: request counts, error rate, the latency sub-metrics that have thresholds (p50 / p95 / p99 / max),
isolation violations, then the server side from the 5-second samples (DB pool, GC, CPU, containers) and the top SQL.
"""
import json, pathlib, re, sys
from collections import defaultdict

sys.stdout.reconfigure(encoding='utf-8')
run = pathlib.Path(sys.argv[1])
ORDER = ['L1', 'L2', 'L3', 'L4', 'L5', 'L6', 'L2N', 'L7']


def ms(v):
    return '—' if v is None else (f'{v / 1000:.2f} s' if v >= 1000 else f'{v:.0f} ms')


def k6_table(name):
    f = run / f'{name}.json'
    if not f.exists():
        return None
    m = json.loads(f.read_text(encoding='utf-8')).get('metrics', {})
    out = []
    reqs = m.get('http_reqs', {}).get('count', 0)
    failed = m.get('http_req_failed', {}).get('value')
    iso = m.get('isolation_violations', {}).get('count', 0)
    out.append(f'- Requests: {reqs:.0f}; failed: {failed * 100:.2f}%' if failed is not None else f'- Requests: {reqs:.0f}')
    out.append(f'- Isolation violations: {iso:.0f}' if 'isolation_violations' in m else '- Isolation violations: not checked in this scenario')
    out.append('')
    out.append('| Measure | p50 | p95 | p99 | max | Threshold met? |')
    out.append('|---|---|---|---|---|---|')
    for key, v in sorted(m.items()):
        if not (key.startswith('http_req_duration{') or key.startswith('iteration_duration')):
            continue
        if 'expected_response' in key:
            continue
        th = v.get('thresholds', {})
        ok = '—' if not th else ('yes' if all(not x for x in th.values()) else 'NO')
        out.append(f"| `{key}` | {ms(v.get('med'))} | {ms(v.get('p(95)'))} | {ms(v.get('p(99)'))} | {ms(v.get('max'))} | {ok} |")
    return '\n'.join(out)


def samples(name):
    f = run / f'{name}.metrics'
    if not f.exists():
        return None
    series = defaultdict(list)
    for line in f.read_text(encoding='utf-8', errors='ignore').splitlines():
        parts = line.split(' ')
        if len(parts) < 3:
            continue
        try:
            series[parts[1]].append((int(parts[0]), float(parts[-1])))
        except ValueError:
            pass

    def pick(prefix):
        return [vals for k, vals in series.items() if k.startswith(prefix)]

    def maxof(prefix):
        all_ = [v for vals in pick(prefix) for _, v in vals]
        return max(all_) if all_ else None

    def delta(prefix):
        tot = 0.0
        for vals in pick(prefix):
            if len(vals) > 1:
                tot += max(0.0, vals[-1][1] - vals[0][1])
        return tot

    acq_n, acq_s = delta('hikaricp_connections_acquire_seconds_count'), delta('hikaricp_connections_acquire_seconds_sum')
    gc_n, gc_s = delta('jvm_gc_pause_seconds_count'), delta('jvm_gc_pause_seconds_sum')
    cpu = [v for vals in pick('process_cpu_usage') for _, v in vals]
    rows = [
        ('DB pool: max active / max size', f"{maxof('hikaricp_connections_active') or 0:.0f} / {maxof('hikaricp_connections_max') or 0:.0f}"),
        ('DB pool: max threads waiting', f"{maxof('hikaricp_connections_pending') or 0:.0f}"),
        ('DB pool: timeouts during the run', f"{delta('hikaricp_connections_timeout_total'):.0f}"),
        ('DB pool: mean acquire time', ms(acq_s / acq_n * 1000) if acq_n else '—'),
        ('DB pool: max acquire time (sampled)', ms((maxof('hikaricp_connections_acquire_seconds_max') or 0) * 1000)),
        ('GC: pauses / total pause time', f"{gc_n:.0f} / {ms(gc_s * 1000)}"),
        ('GC: longest pause (sampled)', ms((maxof('jvm_gc_pause_seconds_max') or 0) * 1000)),
        ('API process CPU: mean / max', f"{(sum(cpu) / len(cpu) * 100 if cpu else 0):.0f}% / {(max(cpu) * 100 if cpu else 0):.0f}%"),
    ]
    dock = run / f'{name}.metrics.docker'
    if dock.exists():
        peak = defaultdict(float)
        for line in dock.read_text(encoding='utf-8', errors='ignore').splitlines():
            p = line.split()
            if len(p) >= 3 and p[2].endswith('%'):
                try:
                    peak[p[1]] = max(peak[p[1]], float(p[2][:-1]))
                except ValueError:
                    pass
        for c in ('wisenquire-staging-api-1', 'wisenquire-staging-mysql-1', 'wisenquire-staging-frontend-1', 'wisenquire-staging-meta-mock-1'):
            if c in peak:
                rows.append((f'Container CPU peak: {c.replace("wisenquire-staging-", "").replace("-1", "")}', f'{peak[c]:.0f}% (of one core = 100%)'))
    return '\n'.join(['| Server measure | Value |', '|---|---|'] + [f'| {a} | {b} |' for a, b in rows])


def top_sql(name, n=5):
    f = run / f'{name}.top-sql.tsv'
    if not f.exists() or not f.read_text(encoding='utf-8', errors='ignore').strip():
        return None
    out = ['| DB time | Calls | Avg | Statement (start) |', '|---|---|---|---|']
    for line in f.read_text(encoding='utf-8', errors='ignore').splitlines()[:n]:
        p = line.split('\t')
        if len(p) >= 4:
            stmt = re.sub(r'\s+', ' ', p[3])[:110].replace('|', '/')
            out.append(f'| {p[0]} s | {p[1]} | {p[2]} ms | `{stmt}` |')
    return '\n'.join(out)


for name in ORDER:
    k = k6_table(name)
    if k is None:
        continue
    print(f'### {name}\n')
    print(k + '\n')
    s = samples(name)
    if s:
        print(s + '\n')
    t = top_sql(name)
    if t:
        print('Top statements by database time:\n')
        print(t + '\n')
    log = run / f'{name}.log'
    if log.exists():
        for line in log.read_text(encoding='utf-8', errors='ignore').splitlines():
            if 'RESULT broadcast' in line:
                print('Broadcast: ' + line.split('RESULT ', 1)[1].split('" source')[0] + '\n')
