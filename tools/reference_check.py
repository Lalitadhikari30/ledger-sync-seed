#!/usr/bin/env python3
"""
Independent reference oracle for ledger-sync (NOT part of the graded Java code).

Purpose: cross-check the Java pipeline's numbers on fixtures/corpus-a.jsonl.
Run from the repo root:   python3 tools/reference_check.py
Stdlib only. Prints: unique transactions, per-account category totals vs
fixtures/corpus-a-totals.json, balance-chain gaps, and the INC-2026-09-11
blast radius. It never adjusts anything to force a match.
"""
import json, re, sys, collections
from decimal import Decimal as D
from datetime import datetime, timedelta

CORPUS = sys.argv[1] if len(sys.argv) > 1 else "fixtures/corpus-a.jsonl"
TOTALS = sys.argv[2] if len(sys.argv) > 2 else "fixtures/corpus-a-totals.json"

AMT = r'(?:Rs\.?|INR)\s*([0-9][0-9,]*(?:\.[0-9]{1,2})?)'
BAL = r'(?:Avl\s*Bal|Available\s*Balance|BalAvl)\s*:?\s*(?:Rs\.?|INR)\s*([0-9][0-9,]*(?:\.[0-9]{1,2})?)'
LIM = r'Avl\s*Limit\s*:?\s*(?:Rs\.?|INR)\s*([0-9][0-9,]*(?:\.[0-9]{1,2})?)'
q = lambda s: D(s.replace(',', '')).quantize(D('0.01'))

def email_ist(txt, off):
    dt = datetime.strptime(txt, '%d %b %Y %H:%M')
    sign = 1 if off[0] == '+' else -1
    delta = timedelta(hours=int(off[1:3]), minutes=int(off[3:5])) * sign
    return dt - delta + timedelta(hours=5, minutes=30)      # -> IST wall clock

def parse(r):
    """-> (acct, ist_datetime, 'D'|'C', amount, merchant, balance|None, is_card) or None"""
    b, s, ch = r['body'], r['sender'], r['channel']
    if ch == 'email' and s in ('alerts@hdfcbank.net', 'alerts@icicibank.com'):
        m = re.search(r'Date: \w+, (\d+ \w+ \d{4} \d\d:\d\d):\d\d ([+-]\d{4})', b)
        a = re.search(r'account ending (\d{4}) has been (debited|credited) with ' + AMT, b)
        mer = re.search(r'Merchant / Remarks: (.+)', b)
        if m and a and mer:
            return (a.group(1), email_ist(*m.groups()), 'D' if a.group(2) == 'debited' else 'C',
                    q(a.group(3)), mer.group(1).strip(), None, False)
        return None
    if ch != 'sms':
        return None
    bal = lambda: (lambda m: q(m.group(1)) if m else None)(re.search(BAL, b, re.I))
    if s == 'AD-HDFCBK-S':
        m = re.search(r'^' + AMT + r' (debited from|credited to) a/c \*\*(\d{4}) on (\d\d-\d\d-\d\d) at (\d\d:\d\d) (?:to|by) (.+?)\.(?:\s|$)', b)
        if m:
            return (m.group(3), datetime.strptime(m.group(4) + ' ' + m.group(5), '%d-%m-%y %H:%M'),
                    'D' if m.group(2).startswith('deb') else 'C', q(m.group(1)), m.group(6), bal(), False)
        m = re.search(r'^(Sent|Received) ' + AMT + r'\s*\n(?:To|From): (.+?)\nOn: (\d\d \w{3} \d\d \d\d:\d\d)\nA/c: XX(\d{4})', b)
        if m:
            return (m.group(5), datetime.strptime(m.group(4), '%d %b %y %H:%M'),
                    'D' if m.group(1) == 'Sent' else 'C', q(m.group(2)), m.group(3), bal(), False)
        m = re.search(r'^' + AMT + r' spent on HDFC Bank Card x(\d{4}) at (.+?) on (\d\d-\d\d-\d\d \d\d:\d\d)\.', b)
        if m:
            return (m.group(2), datetime.strptime(m.group(4), '%d-%m-%y %H:%M'), 'D',
                    q(m.group(1)), m.group(3), None, True)
    if s == 'VM-ICICIB-T':
        m = re.search(r'^Dear Customer, Acct XX(\d{4}) is (debited|credited) with ' + AMT + r' on (\d\d/\d\d/\d{4} \d\d:\d\d)\. Info: (.+?)\.', b)
        if m:
            return (m.group(1), datetime.strptime(m.group(4), '%d/%m/%Y %H:%M'),
                    'D' if m.group(2) == 'debited' else 'C', q(m.group(3)), m.group(5), bal(), False)
        m = re.search(r'^ICICI Bank Acct XX(\d{4}) (Dr|Cr) ' + AMT + r' on (\d\d-\w{3}-\d{4} \d\d:\d\d); (.+?) ref no', b)
        if m:
            return (m.group(1), datetime.strptime(m.group(4), '%d-%b-%Y %H:%M'),
                    'D' if m.group(2) == 'Dr' else 'C', q(m.group(3)), m.group(5), bal(), False)
    return None

rows = [json.loads(l) for l in open(CORPUS) if l.strip()]
groups = collections.OrderedDict()
skipped = 0
for r in rows:
    p = parse(r)
    if not p:
        skipped += 1
        continue
    groups.setdefault((p[0], p[1], p[2], p[3]), []).append((r, p))

T = []
for k, v in groups.items():
    bals = [p[5] for _, p in v if p[5] is not None]
    T.append(dict(acct=k[0], at=k[1], dir=k[2], amt=k[3], mer=v[0][1][4],
                  bal=bals[0] if bals else None, card=v[0][1][6],
                  ids=sorted(r['message_id'] for r, _ in v)))
print(f"messages {len(rows)}  parsed {len(rows)-skipped}  skipped {skipped}  UNIQUE TRANSACTIONS {len(T)}")
print("per account:", dict(collections.Counter(t['acct'] for t in T)))

# transfers: debit on A, credit on B, same amount, <=10 min apart, one-to-one, nearest first
deb = [t for t in T if t['dir'] == 'D' and not t['card']]
cre = [t for t in T if t['dir'] == 'C' and not t['card']]
cands = sorted(((abs((c['at'] - d['at']).total_seconds()), i, j)
                for i, d in enumerate(deb) for j, c in enumerate(cre)
                if d['acct'] != c['acct'] and d['amt'] == c['amt']
                and abs((c['at'] - d['at']).total_seconds()) <= 600))
used_d, used_c, pairs = set(), set(), []
for gap, i, j in cands:
    if i in used_d or j in used_c: continue
    used_d.add(i); used_c.add(j); pairs.append((deb[i], cre[j]))
xfer = {id(x) for p in pairs for x in p}
print("transfer pairs:")
for d, c in pairs: print("  ", d['at'], d['acct'], '->', c['acct'], d['amt'])

def cat(t):
    if id(t) in xfer: return 'TRANSFER'
    if t['dir'] == 'C': return 'INCOME'
    if not t['card'] and t['amt'] <= 100 and t['mer'].upper().startswith('UPI'): return 'MICRO'
    return 'SPEND'
tot = collections.defaultdict(lambda: collections.defaultdict(D))
micro_n = collections.Counter()
for t in T:
    t['cat'] = cat(t); a = t['acct']
    if t['cat'] == 'SPEND': tot[a]['spend'] += t['amt']
    elif t['cat'] == 'INCOME': tot[a]['income'] += t['amt']
    elif t['cat'] == 'MICRO': tot[a]['micro_total'] += t['amt']; micro_n[a] += 1
    else: tot[a]['transferred_out' if t['dir'] == 'D' else 'transferred_in'] += t['amt']

want = json.load(open(TOTALS))['accounts']
print("\n== totals vs corpus-a-totals.json")
for a in sorted(tot):
    got = {k: str(v) for k, v in tot[a].items()}; got['micro_count'] = micro_n[a]
    print(a, got)
    if a in want:
        for k in ('spend', 'income', 'micro_total', 'transferred_out', 'transferred_in', 'micro_count'):
            g = got.get(k, '0.00' if k != 'micro_count' else 0); w = want[a][k]
            if str(g) != str(w):
                print(f"   MISMATCH {k}: got {g} want {w}  (diff {D(str(w)) - D(str(g))})")
    else:
        print("   (account not in totals file - credit card)")
print("total unique:", len(T), " expected:", json.load(open(TOTALS))['transactions_expected'])

print("\n== balance chain (savings accounts only; card 'Avl Limit' is not a chainable balance)")
for a, opening in (('4821', D('48211.40')), ('9075', D('31904.75'))):
    L = sorted([t for t in T if t['acct'] == a], key=lambda t: t['at'])
    run = opening; last_known = None
    for t in L:
        run += t['amt'] if t['dir'] == 'C' else -t['amt']
        if t['bal'] is not None:
            if t['bal'] != run:
                print(f"   GAP acct {a} before {t['at']} ({t['mer']}): stated {t['bal']} vs chain {run} -> residual {t['bal'] - run}")
            run = t['bal']
    print(f"   acct {a}: chain ends at {run}  (bank closing {want[a]['closing_balance']})")

print("\n== INC-2026-09-11 blast radius (old Amounts.first: needs '.dd')")
old = re.compile(r'(?:Rs\.?|INR)\s*([0-9,]+\.[0-9]{2})')
wrong = null = 0; over = D(0)
for r in rows:
    p = parse(r)
    if not p: continue
    m = old.search(r['body'])
    if not m: null += 1
    elif q(m.group(1)) != p[3]: wrong += 1; over += q(m.group(1)) - p[3]
print(f"   messages that returned the BALANCE as the amount: {wrong}; returned nothing: {null}; total overstatement Rs {over}")
