"""Compute empirical latency percentiles for the two engines. Python 3 + NumPy."""
import csv
import math
import re
import sys
from pathlib import Path
import numpy as np
from check_workload import read_matrix, check_counts, fusion_mode

def require(valid, message):
    if not valid:
        raise ValueError(message)

def save(name, rows):
    with (out/(name+'.csv')).open('w',newline='') as f:
        wr=csv.DictWriter(f,fieldnames=list(rows[0]))
        wr.writeheader()
        wr.writerows(rows)
def q(v,p):
    return np.sort(v)[int(math.ceil(len(v)*p/100))-1]
def readlogs(f):
    t={k:[] for k in ['pause','safepoint','stall','jit','zip_jit','cycle']}
    starts={}
    for line in f.open():
        m=re.match(r'^\[(\d+)ns\]',line)
        if not m: continue
        end=int(m.group(1))
        if '[jit,compilation' in line:
            t['jit'].append((end,end+1))
            if 'ZipConcatOperator::' in line or 'StringSequence::' in line:
                t['zip_jit'].append((end,end+1))
        elif '[gc,phases' in line and ') Pause ' in line:
            m=re.search(r'([0-9.]+)ms\s*$',line)
            if m:t['pause'].append((end-int(float(m[1])*1e6),end))
        elif 'Safepoint "' in line:
            d=int(re.search(r'Total: (\d+) ns',line)[1])
            t['safepoint'].append((end-d,end))
        elif 'Allocation Stall (' in line and '[gc,stats' not in line:
            m=re.search(r'([0-9.]+)ms\s*$',line)
            if m:t['stall'].append((end-int(float(m[1])*1e6),end))
        elif 'Garbage Collection (' in line and 'GC(' in line:
            key=int(re.search(r'GC\((\d+)\)',line)[1])
            if '[gc,start' in line: starts[key]=end
            elif key in starts:t['cycle'].append((starts.pop(key),end))
    # A logged allocation stall is per allocating thread. Report only overlap
    # with the union of all such intervals in the VM, never assign it to a worker.
    union=[]
    for begin,end in sorted(t['stall']):
        if union and union[-1][1]>=begin:
            union[-1]=(union[-1][0],max(end,union[-1][1]))
        else: union.append((begin,end))
    t["stall"]=union
    return t
def enrich(f):
    a=np.genfromtxt(f,delimiter=',',names=True,dtype=['U80']+[np.int64]*6)
    require(a.size >= 2 and np.all(a['wall_ns'] > 0) and np.all(a['bytes'] > 0)
            and np.all(a['cpu_ns'] >= 0), f'Incomplete timing or counters in {f}')
    return enrich_thread(a,readlogs(f.with_suffix('.log')),f)

def enrich_thread(a,logs,f):
    begins=a['start_ns']; ends=begins+a['wall_ns']
    require((ends[:-1]<=begins[1:]).all(), f'Overlapping wall times in {f}')
    d={k:a[k] for k in a.dtype.names}
    for key,spans in logs.items():
        vals=np.zeros(len(a),dtype=np.int64)
        for start,end in spans:
            if start>ends[-1] or end<begins[0]:continue
            left=np.searchsorted(ends,start,side="right")
            right=np.searchsorted(begins,end,side="left")
            if left>=right:continue
            vals[left:right]+=np.minimum(ends[left:right],end)-np.maximum(begins[left:right],start)
        d[key]=vals
    d['fork']=np.repeat(f.stem,len(a))
    return d
def concat(sets):return {k:np.concatenate([s[k] for s in sets]) for k in sets[0]}
def select(data,mask):return {k:x[mask] for k,x in data.items()}
def paired_ci(d,group=1,reps=5000):
    # Stratify the bootstrap by JVM. A and B receive exactly the same block weights.
    # Resample whole blocks, leaving the order and times inside each block unchanged.
    rng=np.random.default_rng(220915+group)
    bids=np.zeros(len(d['block']),dtype=np.int64)
    weights=[];offset=0
    for name in np.unique(d['fork']):
        subset=d['fork']==name
        ids=d['block'][subset]//group
        k=int(ids.max()+1)
        require(len(np.unique(np.bincount(ids)))==1, 'Unequal block sizes')
        weights.append(rng.multinomial(k,np.full(k,1/k),size=reps).astype(np.int16))
        bids[subset]=ids+offset
        offset+=k
    weights=np.hstack(weights)
    bootstrap=[]
    for version in [0,1]:
        m=d['version']==version
        wall=d['wall_ns'][m]; order=np.argsort(wall)[::-1]
        require(np.all(weights @ np.bincount(bids[m])==len(wall)), 'Unpaired bootstrap blocks')
        rank=len(wall)-int(math.ceil(.99*len(wall)))+1
        wall=wall[order]; idx=bids[m][order]
        # Only read the sorted tail. Grow if a resample needs a lower observation.
        width=min(len(idx),rank*5)
        while True:
            c=np.cumsum(weights[:,idx[:width]],axis=1,dtype=np.int32)
            if c[:,-1].min()>=rank:break
            require(width<len(idx), 'Invalid bootstrap rank')
            width=min(len(idx),width*2)
        bootstrap.append(wall[np.argmax(c>=rank,axis=1)])
    return np.quantile((bootstrap[1]/bootstrap[0]-1)*100,[.025,.975])

def metrics(d):
    w=d['wall_ns']
    result={'n':len(w)}
    for p in (50,95,99,100):
        result['p%d_ms'%p]=round(q(w,p)/1e6,6)
    result['avg_cpu_ms']=round(d['cpu_ns'].mean()/1e6,6)
    result['avg_bytes']=round(d['bytes'].mean())
    result['avg_mib']=round(d['bytes'].mean()/1048576,5)
    result['over_50ms']=int((w>50000000).sum())
    tail=np.argsort(w)[-int(math.ceil(.01*len(w))):]
    for key in ('pause','stall','safepoint','jit','zip_jit','cycle'):
        result[key+'_requests']=int((d[key]>0).sum())
        result[key+'_slowest_1pct']=int((d[key][tail]>0).sum())
    return result

def tail_status(n, ci, rounds):
    if n < 100:
        return 'max_only'
    if n < 1000:
        return 'low_sample'
    if ci[0] == '':
        return 'few_blocks'
    if len(rounds) < 2:
        return 'single_round'
    if ci[0] <= 0 <= ci[1]:
        return 'inconclusive'
    if ci[1] < 0 and all(delta < 0 for delta in rounds):
        return 'lower'
    if ci[0] > 0 and all(delta > 0 for delta in rounds):
        return 'higher'
    return 'inconsistent'


def host_summary(forks):
    if not (raw/'host.csv').exists():return
    table=[]
    for label,d in forks.items():
        counters=raw/('host-'+label+'.csv')
        if not counters.is_file():counters=raw/'host.csv'
        host=np.loadtxt(counters,delimiter=',',skiprows=1,dtype=np.int64)
        for name in np.unique(d['scenario']):
            mask=d['scenario']==name
            start=d['start_ns'][mask][0]
            end=(d['start_ns']+d['wall_ns'])[mask][-1]
            samples=host[(host[:,0]>=start)&(host[:,0]<=end)]
            if len(samples)<3:continue
            diff=samples[-1]-samples[0]
            table.append(dict(fork=label,scenario=name,seconds=round(diff[0]/1e9,3),
                              steal_pct=round(100*diff[-1]/sum(diff[1:]),2),
                              max_gap_ms=round(np.diff(samples[:,0]).max()/1e6,2)))
    if table:save('host',table)

def main():
    cfg=read_matrix(root/'matrix.csv')
    counts=check_counts(root, cfg, allow_historical=True)
    fusion=fusion_mode(root)
    forks={p.stem:enrich(p) for p in sorted(raw.glob('p[0-9]*.csv'))}
    require(forks, 'Missing timing data')
    for label,d in forks.items():
        require(set(d['scenario'])<=set(cfg), f'Unknown scenario in {label}')
        for name in np.unique(d['scenario']):
            case=cfg[name]
            a=d['version'][d['scenario']==name]
            burst=int(case['burst'])
            n=int(case['n'])
            require(len(a)==2*n, f'Wrong sample count for {name} in {label}')
            blocks=d['block'][d['scenario']==name]
            require(np.array_equal(blocks, np.arange(2*n)//(2*int(case['block']))),
                    f'Incomplete blocks for {name} in {label}')
            pairs=a.reshape(-1,2,burst)
            require(np.all(pairs[:,:,0:1]==pairs) and np.all(pairs[:,0,0]+pairs[:,1,0]==1)
                    and np.all((a==0)|(a==1)), f'Unpaired samples for {name} in {label}')
    # An interrupted round may be resumed in a separate JVM with a shorter matrix.
    # Each occurrence must be complete and every case must appear equally often.
    repetitions=[sum(name in d['scenario'] for d in forks.values()) for name in cfg]
    require(min(repetitions)==max(repetitions) and min(repetitions)>0, 'Missing scenario or round')
    data=concat(list(forks.values()))
    host_summary(forks)
    per_run=[]
    summary=[]
    for name,case in cfg.items():
        case_data=select(data,data['scenario']==name)
        stats=[]
        round_p99={}
        for v,version in enumerate(('base','patch')):
            d=select(case_data,case_data['version']==v)
            for label in forks:
                sub=select(d,d['fork']==label)
                if len(sub['wall_ns']):
                    sample=metrics(sub)
                    round_p99.setdefault(label, []).append(sample['p99_ms'])
                    per_run.append(dict(scenario=name,fork=label,version=version,**sample))
            stats.append(metrics(d))
        n=stats[0]['n']
        line=dict(scenario=name,fusion=fusion,hits=case['hits'],outputs=case['outputs'],distinct=case['distinct'],
                  missing50=case['missing50'],ceil=case['ceil'],n_per_version=n,
                  output_positions=int(counts['base'][name]['output_positions']),
                  grouped=case.get('grouped', 0),
                  base_double_joins=int(counts['base'][name]['double_joins']),
                  double_joins=int(counts['patch'][name]['double_joins']),
                  position_hits=counts['patch'][name].get('position_hits',0),
                  position_misses=counts['patch'][name].get('position_misses',0),
                  projected_rows=counts['patch'][name].get('projected_rows',0),
                  boxed_reads=counts['patch'][name].get('boxed_reads',0),
                  base_fast_joins=int(counts['base'][name]['integer_fast_path']),
                  fast_joins=int(counts['patch'][name]['integer_fast_path']),
                  triple_calls=counts['patch'][name].get('triple_calls',0),
                  primitive_reads=counts['patch'][name].get('primitive_reads',0),
                  base_pair_calls=counts['base'][name]['pair_calls'],base_cache_hits=counts['base'][name]['cache_hits'],
                  pair_calls=counts['patch'][name]['pair_calls'],cache_hits=counts['patch'][name]['cache_hits'],
                  approx_tail_n=int(math.ceil(.01*n)))
        for key in ('p50_ms','p95_ms','p99_ms','p100_ms','avg_cpu_ms','avg_mib','avg_bytes','over_50ms'):
            a,b=[r[key] for r in stats]
            line['base_'+key]=a
            line['patch_'+key]=b
            line['change_'+key+'_pct']=round(100*(b/a-1),2) if a else ''
        blocks_per_fork=int(case['n'])//int(case['block'])
        ci=paired_ci(case_data) if n>=1000 and blocks_per_fork>=10 else ('','')
        line['p99_status']=tail_status(n, ci, [b-a for a,b in round_p99.values()])
        line['p99_lo_pct'],line['p99_hi_pct']=[round(float(x),2) if x!='' else '' for x in ci]
        summary.append(line)
        print('%-15s %5d %7d | p50 %7.2f %7.2f | p99 %7.2f %7.2f %6.1f%% | MiB %6.2f %6.2f | CPU %6.2f %6.2f | %s'%(
            name,n,line['double_joins'],line['base_p50_ms'],line['patch_p50_ms'],line['base_p99_ms'],
            line['patch_p99_ms'],line['change_p99_ms_pct'],line['base_avg_mib'],line['patch_avg_mib'],
            line['base_avg_cpu_ms'],line['patch_avg_cpu_ms'],line['p99_status']))
    save('summary',summary)
    save('per_run',per_run)
    print('Measured requests:',len(data['wall_ns']))

if __name__=='__main__':
    root = Path(sys.argv[1]) if len(sys.argv) > 1 else Path.cwd()
    out = root / 'report'
    raw = root / 'raw'
    out.mkdir(exist_ok=True)
    main()
