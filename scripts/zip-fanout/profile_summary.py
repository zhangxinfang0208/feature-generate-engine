"""Produce comparable inclusive weights and interactive flame graphs for the measured API path."""
import csv
import runpy
import sys
from pathlib import Path
from check_workload import fusion_mode

render = runpy.run_path(str(Path(__file__).resolve().parents[1] / 'render-jfr-flames.py'))['render']
dest = Path(sys.argv[1])
names = ['ZipConcatOperator.evaluateBatch', 'ZipConcatOperator.zipSequences',
         'ZipConcatOperator.zipPair', 'ZipConcatOperator.joinDouble', 'ZipConcatOperator.appendDouble',
         'DoubleToDecimal.', 'Double.valueOf', 'Double.toString', 'SequenceTransformExecutor.',
         'StringConcatHelper.', 'StringBuilder.', 'StringSequence.', 'CalculateDeltaSequenceOperator.',
         'SliceByIndicesOperator.', 'ToBigintOperator.', 'FindIndicesOperator.', 'ExternalValueMaterializer.']
parts = []
summary = []
for version in ('base', 'patch'):
    for kind, unit in [('cpu', 'samples'), ('allocation', 'bytes')]:
        f = dest / version / (kind + '.folded')
        total = 0
        count = {name: 0 for name in names}
        for line in f.read_text().splitlines():
            stack, weight = line.rsplit(' ', 1)
            weight = int(weight)
            total += weight
            for name in names:
                if name in stack:
                    count[name] += weight
        for name in names:
            summary.append(dict(version=version, series=kind, method=name, weight=count[name],
                                total=total, inclusive_pct=round(100 * count[name] / total, 3)))
        label = '基线' if version == 'base' else '补丁'
        series = 'Java 执行采样' if kind == 'cpu' else '分配采样估算'
        svg, height = render(f, label + ' · ' + series, unit)
        # Preserve each SVG's own dimensions for zooming.
        parts.append('<section id="' + version + '-' + kind + '">' + svg + '</section>')

with (dest / 'hotspots.csv').open('w', newline='') as file:
    writer = csv.DictWriter(file, fieldnames=list(summary[0]))
    writer.writeheader()
    writer.writerows(summary)

mode = '开启融合' if fusion_mode(dest.parent) else '关闭融合'
page = """<!doctype html><html lang="zh-CN"><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>20 条拼接表达式 · JFR 调用栈</title>
<style>
body{background:#f3f6fa;color:#17243b;font-family:system-ui,sans-serif;margin:20px}
p{line-height:1.7}nav{display:flex;gap:12px;flex-wrap:wrap;position:sticky;top:0;z-index:2;padding:14px;background:white}
input,button{font:inherit;padding:6px 12px;border:1px solid #b6c4d6;border-radius:6px}
button{color:white;background:#145b77;cursor:pointer}
svg{width:100%;height:auto;min-width:1024px}g{cursor:pointer}
section{margin:16px 0;background:white;padding:12px;overflow:auto;scroll-margin-top:95px}
label{align-self:center}
</style>
<h2>""" + mode + """ · 20 条独立拼接表达式 · 每个候选命中 16 条</h2>
<p>每次请求有 200 个候选，共 64,000 次外层拼接。两版各自预热后独立采样。执行图的宽度按 Java 栈样本数计算，分配图按采样权重估算。父子栈的百分比有重叠。点击矩形放大，悬停查看占比。</p>
<nav><input id="q" type="search" placeholder="按方法或类名查找" aria-label="搜索栈帧">
<button id="reset">还原</button>
<label><a href="#base-cpu">基线执行</a></label><label><a href="#patch-cpu">补丁执行</a></label>
<label><a href="#base-allocation">基线分配</a></label><label><a href="#patch-allocation">补丁分配</a></label></nav>
""" + ''.join(parts) + """
<script>
const plots=[...document.querySelectorAll('svg')];
const frames=[...document.querySelectorAll('g[data-name]')];
const q=document.querySelector('#q');
plots.forEach(s=>s.dataset.view=s.getAttribute('viewBox'));
frames.forEach(g=>g.onclick=()=>{
 const r=g.querySelector('rect'),s=g.ownerSVGElement;
 s.setAttribute('viewBox',[r.x.baseVal.value,0,Math.max(.001,r.width.baseVal.value),s.dataset.view.split(' ')[3]].join(' '));
});
q.oninput=()=>frames.forEach(g=>g.style.opacity=g.dataset.name.toLowerCase().includes(q.value.toLowerCase())?1:.16);
document.querySelector('#reset').onclick=()=>{
 q.value='';q.oninput();plots.forEach(s=>s.setAttribute('viewBox',s.dataset.view));
};
</script></html>"""
(dest / 'flames.html').write_text(page, encoding='utf-8')
