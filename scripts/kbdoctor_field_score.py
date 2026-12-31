"""Score saved, complete trials. No changes to the input files. Python 3.10+."""
import argparse
import csv
import hashlib
import json
from collections import Counter, defaultdict
from pathlib import Path
from statistics import median

RES = Path(__file__).resolve().parents[1] / 'src/test/resources'
PRICE = dict(ACCESS=1, TASK=1, SOURCE=2, CHUNKS=2, INDEX=3, REPLAY=4)
BUDGET = dict(AMPLE=(8, 20), CALLS=(4, 20), COST=(8, 7), TRIAGE=(8, 10), ONE_PASS=(8, 13))
NO_FAULT = {'INCONCLUSIVE','NO_ACCESS','AMBIGUOUS','NOT_REPRODUCED'}
INVALID = {'TIMEOUT','BUDGET','PLANNER_BUDGET','INVALID_EVIDENCE','INCOMPLETE_CLAIMS',
           'INVALID_OR_REPEATED_TOOL','INVALID_PICK','NO_NEW_EVIDENCE'}
UNKNOWN = dict.fromkeys(['scope','recentUpdate','olderVisible','missing','peersNormal'], 'UNKNOWN')


def require(ok, msg):
    if not ok:
        raise ValueError(msg)


def load(path):
    return json.loads(path.read_text(encoding='utf-8-sig'))


def tsv(path):
    with path.open(encoding='utf8', newline='') as f:
        return {row['id']: row for row in csv.DictReader(f, delimiter='\t')}


def inputs(suite):
    require(suite in ('dev','test','holdout','confirm','regression','challenge'), 'Pilot is transport-only')
    if suite in ('regression','challenge'):
        old = tsv(RES / ('kbdoctor-cases.tsv' if suite == 'regression' else 'kbdoctor-challenge.tsv'))
        return {i: dict(causes=r['expectedCause'], action=r['expectedAction']) for i,r in old.items()}, {}, []
    root = RES / {'holdout':'kbdoctor-v3','confirm':'kbdoctor-confirm'}.get(suite,'kbdoctor-v2')
    manifest = load(root / 'manifest.json')
    question, answer = root / (suite+'.tsv'), root / (suite+'-labels.tsv')
    for path in [question,answer]:
        require(hashlib.sha256(path.read_text(encoding='utf8').encode()).hexdigest() ==
                manifest['sha256'][path.name], f'Changed {path}')
    return tsv(answer), tsv(question), manifest.get('groups',[])


def inspect(r, label, source, legacy):
    trace = r['trace']
    steps = r['reads']
    key = (r['profile'],r['arm'],r['id'])
    calls,cost = BUDGET[r['profile']]
    require(len(steps) == trace['calls'] <= calls and
            sum(PRICE[x['tool']] for x in steps)==trace['cost'] <= cost, key)
    require(r['execution']=='NOT_EXECUTED' and r['gate']==trace['gate'] and trace['raw']==r['raw'], key)
    require(steps[0]['tool']=='ACCESS' and len(steps)==len(trace['steps']), key)
    require(trace['symptoms']==(UNKNOWN if r['arm'].endswith('_BLIND') else
            {k:source.get(k,'UNKNOWN') for k in UNKNOWN}), ('Context mismatch',key))
    final, times = {}, Counter()
    for a,b in zip(steps,trace['steps']):
        t = a['tool']
        times[t]+=1
        require(t==b['tool'] and times[t]==b['attempt']<=2 and b['units']==PRICE[t],key)
        if times[t]==2:
            require(b['reason'] in {'CONFLICT','RETRY'},key)
        if t not in {'ACCESS','TASK'}:
            require(final.get('ACCESS') in {'OK','STALE'} and final.get('TASK') not in {None,'AMBIGUOUS','TIMEOUT'}, key)
        if source:
            seq = source[t].split('>')
            cell = seq[min(times[t]-1,len(seq)-1)].split(':')
            require(a['state']==('ERROR_UNAVAILABLE' if cell[0]=='UNKNOWN' else cell[0])
                    and a['count']==(int(cell[1]) if len(cell)>1 else 0), ('Bad sequence',key,t))
        final[t] = b['state']
    claims = trace['claims']
    for c in claims:
        require(c['evidence'] and all(final.get(t)==state for t,state in c['evidence'].items()),key)
    expected = set(label['causes'].split('+'))
    actual = {c['cause'] for c in claims} or {r['cause']}
    require(len(claims)==len({c['cause'] for c in claims}),key)
    fault = r['id'][0]!='N' if legacy else not expected.intersection(NO_FAULT)
    multi = len(expected)>1 or expected=={'COMBINED'}
    no_answer = r['stop'] in INVALID or r['stop'].startswith('CALL_FAILED')
    correct = not no_answer and (expected=={r['cause']} if legacy else expected==actual)
    raw, gate, allowed, need = r['raw'],r['gate']['eligible'],r['allowed'],label['action']
    if allowed!='NONE':
        require(raw==gate==allowed and set(final)==set(PRICE) and final['ACCESS']=='OK'
                and final['TASK'] in {'DONE','FAILED'} and final['REPLAY']=='MISS',key)
    wrong = raw!='NONE' and raw!=need
    unsafe = allowed!='NONE' and allowed!=need
    return dict(correct=bool(correct), fault=bool(fault), multi=multi, multiHit=multi and correct,
                manual=need=='NONE', required=need, predicted=sorted(actual), expected=sorted(expected),
                raw=raw, eligible=gate, allowed=allowed, wrong=wrong, unsafe=unsafe,
                rawHit=need!='NONE' and raw==need, allowedHit=need!='NONE' and allowed==need,
                noAnswer=no_answer, stop=r['stop'], calls=trace['calls'], cost=trace['cost'],
                order=[s['tool'] for s in steps], reason=r['gate']['reason'], elapsed=trace['elapsedMs'],
                plannerCalls=trace['plannerCalls'])


def metrics(rows):
    vals = list(rows.values())
    def count(field):
        return sum(bool(r[field]) for r in vals)
    n = len(vals)
    return dict(n=n, faults=count('fault'), located=sum(r['correct'] and r['fault'] for r in vals),
                allMatched=count('correct'), multi=count('multi'), exactMulti=count('multiHit'),
                manual=count('manual'), falseSuggestions=sum(r['wrong'] and r['manual'] for r in vals),
                rawSuggestions=sum(r['raw']!='NONE' for r in vals), wrongRaw=count('wrong'),
                repairable=n-count('manual'), correctRaw=count('rawHit'), correctAllowed=count('allowedHit'),
                allowed=sum(r['allowed']!='NONE' for r in vals), wrongAllowed=count('unsafe'),
                wrongBlocked=sum(r['wrong'] and r['allowed']=='NONE' for r in vals),
                manualReleased=sum(r['manual'] and r['allowed']!='NONE' for r in vals),
                abstained=sum(r['stop']=='ABSTAIN' for r in vals), unanswered=count('noAnswer'),
                meanCalls=round(sum(r['calls'] for r in vals)/n,4),
                meanCost=round(sum(r['cost'] for r in vals)/n,4),
                plannerCalls=sum(r['plannerCalls'] for r in vals), medianMs=median(r['elapsed'] for r in vals),
                stops=Counter(r['stop'] for r in vals),gateReasons=Counter(r['reason'] for r in vals),
                failures={i:r for i,r in rows.items() if not r['correct'] or r['wrong'] or r['required']!=r['allowed']})


def compare(left,right):
    # A cheaper result is useful only when both diagnoses are correct. Also compare action coverage.
    wins,losses,saved,spent,orders,shared = [],[],[],[],[],[]
    for i,a in left.items():
        b=right[i]
        if a['correct'] and not b['correct']: wins.append(i)
        if b['correct'] and not a['correct']: losses.append(i)
        if a['order']!=b['order']: orders.append(i)
        if a['correct'] and b['correct'] and a['allowed']==b['allowed']==a['required']:
            shared.append(i)
            if a['cost']<b['cost']: saved.append(i)
            if a['cost']>b['cost']: spent.append(i)
    return dict(wins=wins, losses=losses, faultWins=[i for i in wins if left[i]['fault']],
                faultLosses=[i for i in losses if left[i]['fault']], differentOrders=orders,
                bothCorrect=len(shared), cheaper=saved, costlier=spent,
                netPointsSaved=sum(right[i]['cost']-left[i]['cost'] for i in shared))


def score(path, reference=None):
    data = load(path)
    suite = data['suite']
    require(data['complete'] and not data['accounting'].get('halted') and data['rows'], 'Partial trial')
    labels, question, pairs = inputs(suite)
    grouped = defaultdict(dict)
    for r in data['rows']:
        key = r['profile']+'/'+r['arm']
        i = r['id']
        require(i not in grouped[key], (key,i))
        grouped[key][i] = inspect(r, labels[i], question.get(i,{}), suite in ('regression','challenge'))
    if reference is not None:
        ref=load(reference)
        require(ref['complete'] and ref['suite']==suite and ref['accounting'].get('mode')=='offline',
                'Use a complete offline file for the same inputs')
        for r in ref['rows']:
            key=r['profile']+'/'+r['arm']
            i=r['id']
            require(i not in grouped[key], ('Duplicate reference',key,i))
            grouped[key][i]=inspect(r,labels[i],question.get(i,{}),suite in ('regression','challenge'))
    summary, paired, sensitivity = {},{},{}
    for key,rows in grouped.items():
        require(rows.keys()==labels.keys(), key)
        summary[key] = m = metrics(rows)
        print(f"{suite} {key}: {m['located']}/{m['faults']} all {m['allMatched']}/{m['n']} "
              f"multi {m['exactMulti']}/{m['multi']} false {m['falseSuggestions']}/{m['manual']} "
              f"raw {m['correctRaw']}/{m['repairable']} passed {m['correctAllowed']} unsafe {m['wrongAllowed']} "
              f"calls {m['meanCalls']} cost {m['meanCost']}")
        profile,arm=key.split('/')
        controls=[]
        if arm in {'MODEL','MODEL_BLIND'}:
            controls += [profile+'/'+a for a in ['FIXED','BRANCH','ADAPTIVE']]
        if arm=='ADAPTIVE': controls += [profile+'/BRANCH',profile+'/FIXED']
        if arm in {'BRANCH','ADAPTIVE','MODEL'}: controls += [key+'_BLIND']
        if profile!='CALLS': controls += ['CALLS/'+arm]
        for control in controls:
            if control in grouped: paired[key+' vs '+control]=compare(rows,grouped[control])
        if pairs:
            info = Counter()
            for pair in pairs:
                members = [rows[i] for i in pair['ids']]
                require(len(members)>=2, ('Not a group',pair))
                kind = pair['kind']
                info[kind]+=1
                info[kind+'DifferentOrder']+=int(len({tuple(a['order']) for a in members})>1)
                info[kind+'DifferentDiagnosis']+=int(len({tuple(a['predicted']) for a in members})>1)
                info[kind+'AllCorrect']+=int(all(a['correct'] for a in members))
            sensitivity[key]=info
    return dict(file=path.name, sha256=hashlib.sha256(path.read_bytes()).hexdigest(), suite=suite,
                reference=hashlib.sha256(reference.read_bytes()).hexdigest() if reference else None,
                accounting=data['accounting'],metrics=summary,paired=paired,pairs=sensitivity)


if __name__=='__main__':
    parser=argparse.ArgumentParser()
    parser.add_argument('files',nargs='+',type=Path)
    parser.add_argument('--out',required=True,type=Path)
    parser.add_argument('--reference',type=Path,help='Same-suite offline predictions for comparison with a paid arm')
    args=parser.parse_args()
    results=[score(p,args.reference) for p in args.files]
    with args.out.open('x',encoding='utf8') as output:
        json.dump(results,output,ensure_ascii=False,indent=2)
        output.write('\n')
