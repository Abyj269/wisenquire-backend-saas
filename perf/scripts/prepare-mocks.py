"""Phase 0.5: copies the staging fake-Meta mappings into perf/.generated/meta-mock, each answering after 300-1500 ms."""
import json, pathlib, shutil, sys
root = pathlib.Path(__file__).resolve().parents[2]
src = root / 'deploy' / 'staging' / 'meta-mock'
dst = root / 'perf' / '.generated' / 'meta-mock'
if dst.exists():
    shutil.rmtree(dst)
shutil.copytree(src, dst)
count = 0
for f in (dst / 'mappings').glob('*.json'):
    data = json.loads(f.read_text(encoding='utf-8'))
    items = data.get('mappings', [data])
    for m in items:
        m.setdefault('response', {})['delayDistribution'] = {'type': 'uniform', 'lower': 300, 'upper': 1500}
        count += 1
    f.write_text(json.dumps(data, indent=2), encoding='utf-8')
print(f'{count} fake-Meta answers now wait 300-1500 ms ({dst})')
