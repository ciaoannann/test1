# ChatGPT 那邊的麥克風規矩（0.99.64）。跟 mic.py 同一個意思，只是「關」一律走手機系統那一邊，ChatGPT 自己那顆鈕只有他用手按。
# 所有情況全部走一遍：sys 系統關著、btn ChatGPT 那顆開著、hold 說過靜音、park 0/1自己/2助理、gpt 還在 ChatGPT、want 等著把那顆按開、vis 看得到畫面
from collections import deque
import sys
OLD='old' in sys.argv
A='sys btn hold park gpt want vis'.split()
def heard(s): return s['gpt'] and s['btn'] and not s['sys']
def smute(s):                       # setCallMute(true)
    if OLD: return
    s['want']=0; s['sys']=1
def sopen(s): s['sys']=0             # setCallMute(false)
def peek(s):                        # gptLook：看得到、想開、關著就按
    if s['want'] and s['vis'] and not s['sys']:
        s['btn']=1; s['want']=0
    elif s['btn']: s['want']=0
def own(s):
    if not s['btn'] and not OLD: s['want']=1
def toggle(s,park,auto=0):
    if not park and not auto: own(s)
    s['park']=(2 if auto else 1) if park else 0
    if auto and s['hold']: return
    held=s['hold']
    if held: s['hold']=0
    if held and park: pass
    elif park: smute(s)
    else: sopen(s)
def cmd(s,c):
    if c=='靜音':
        if s['park']: return
        if not s['hold']: s['hold']=1; smute(s)
    elif c=='收音':
        if s['park']: return
        s['hold']=0; sopen(s); own(s)
        if s['want'] and not s['vis']: s['vis']=1       # 暗著就叫亮
    elif c=='點三下':
        if s['park']: toggle(s,0); s['vis']=1
        else: toggle(s,1)
    elif c=='助理自己醒' and not s['park']: toggle(s,1,1)
    elif c=='助理自己結束' and s['park']==2: toggle(s,0,1)
    elif c=='用手按那顆' and s['vis'] and not s['park']: s['btn']^=1; s['want']=0
    elif c=='螢幕暗亮': s['vis']^=1
    elif c=='離開':                   # Hey Claude、自己回 Claude、它掛斷
        s['gpt']=0; s['hold']=0; s['sys']=0; s['want']=0; s['park']=0
C='靜音 收音 點三下 助理自己醒 助理自己結束 用手按那顆 螢幕暗亮 離開'.split()
st=dict(sys=0,btn=1,hold=0,park=0,gpt=1,want=0,vis=1)
seen={tuple(st[a] for a in A)}; q=deque([(st,[])]); bad={}
def no(n,p):
    if n not in bad: bad[n]=p
while q:
    s,p=q.popleft()
    if not s['gpt']: continue
    for c in C:
        t=dict(s); was=heard(s); cmd(t,c); peek(t); pp=p+[c]
        if c=='靜音' and not t['park'] and heard(t): no('說了靜音還聽得到',pp)
        if c in('收音',) and not t['park'] and not heard(t): no('說了收音還聽不到',pp)
        if c=='點三下' and not t['park'] and not heard(t): no('點三下回來聽不到',pp)
        if t['park'] and heard(t): no('人在 Rokid 那邊還聽得到',pp)
        if c in('助理自己結束','助理自己醒','螢幕暗亮') and heard(t) and not was and not(c=='助理自己結束' and s['park']==2 and s['btn'] and not s['hold']) and not s['want']: no('不是他叫的卻自己打開',pp)
        if not t['gpt'] and not t['park'] and t['sys']: no('離開 ChatGPT 系統的麥克風還關著',pp)
        k=tuple(t[a] for a in A)
        if k not in seen: seen.add(k); q.append((t,pp))
print('走過',len(seen),'種情況；'+('全部對' if not bad else '有問題：'))
for n,p in bad.items(): print(' ',n,'：',' → '.join(p))
