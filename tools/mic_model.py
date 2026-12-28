# 把 MirrorService 裡跟麥克風有關的規則搬到電腦上，所有情況全部走一遍。FIX 內是要補的洞，方便比較前後。
from collections import namedtuple,deque
import itertools,sys
F=dict(sysbtn=1,own=1,ask=1,lock=1,hour=1,watch=1,ended=1,truth=1,leave=1,guard=1,reset=1)
class S:
    __slots__='place pocket parked voice btn sys hold ours seen earpr hand rec ask watch hopen jb'.split()
    # place: claude/other/dark/pw(鎖著要密碼)；parked: 0/1自己/2助理；btn: Claude 那顆真的開著；sys: 系統麥克風被關；hold: micHold；ours: mutedByUs
    # seen: 最後看到的按鈕(1開0關None沒看過)
    def __init__(s,**k):
        for a in s.__slots__: setattr(s,a,k.get(a,0))
    def key(s): return tuple(getattr(s,a) for a in s.__slots__)
    def copy(s): return S(**{a:getattr(s,a) for a in s.__slots__})
def hears(s): return bool(s.voice and s.btn and not s.sys)
def away(s): return bool(s.voice and not s.parked and s.place!='claude')
def rest(s): return bool(not s.voice and not s.parked and not s.hold and not away(s))
def helper(s): return bool(s.parked or s.hold or away(s) or rest(s))
def off(s): return s.seen==0
def vis(s): return s.place=='claude' and s.voice
def setMute(s,m):
    if not m and not s.ours: return 'notours'
    if not vis(s): return 'blind'
    if m:
        if not s.btn: s.ours=0; return 'watch'
        s.btn=0; s.ours=1; s.seen=0; return 'ok'
    if s.btn: s.ours=0; s.seen=1; return 'already'
    s.btn=1; s.ours=0; s.seen=1; return 'ok'
def shut(s,r):
    if (s.ours and (off(s) or not F['truth'])) or s.sys or r!='blind': return
    if s.voice: s.sys=1
def own(s):
    if F['own']:
        if s.voice and off(s): s.ours=1
    elif not(s.hold or s.ours or s.sys) and s.voice and off(s): s.ours=1
def enter(s):
    if s.place=='claude': s.pocket=1; s.ask=2 if s.ask==1 else s.ask
def openVoice(s):
    if s.place=='pw': return            # 等指紋，沒按就不做
    s.place='claude'
    if not s.voice: s.voice=1; s.btn=1; s.seen=1      # 新開的語音，麥克風是開的
    if not s.pocket: enter(s)
    elif F['ask'] and s.ask==1: s.ask=2
def bring(s):
    if s.place in('other','claude'): s.place='claude'     # 鎖著、暗著叫不出來
def claudePocket(s):
    if s.parked: return
    if s.pocket and s.place=='claude':
        if s.ask==1: s.ask=2
        return
    openVoice(s)
def toggle(s,park,auto=False):
    if not park and not auto: own(s)
    s.parked=(2 if auto else 1) if park else 0; s.hopen=0
    if auto and s.hold:
        if F['reset'] and s.voice and s.place!='claude': s.sys=1
        return
    held=s.hold
    if held: s.hold=0; s.ours=1 if off(s) or not F['truth'] else 0
    r='held' if held and park else setMute(s,park)
    if park:
        if not held: shut(s,r)
        elif F['reset'] and s.voice and s.place!='claude': s.sys=1
        s.watch=int(not s.ours and not s.sys)
    else:
        s.watch=0
        if s.sys: s.sys=0
def unmute(s):
    if not s.hold:
        if s.parked or not s.voice or not(off(s) or s.sys or s.ours): return
    s.hold=0; s.watch=0
    if s.sys:
        s.sys=0
        if not F['sysbtn']: return
        if not(off(s) or s.ours): return
    s.ours=1; setMute(s,0)
    if s.ours:
        if s.place in('dark','pw'): claudePocket(s)
        elif s.place!='claude': bring(s)
def allIn(s):
    if not s.parked: own(s)
    if s.parked: toggle(s,False)
    elif s.hold: unmute(s)
    openVoice(s)
def back(s):    # Hey Claude（小幫手聽到）
    if not s.parked: own(s)
    if rest(s): allIn(s); return
    if not s.parked and (away(s) or s.hold) and s.place in('dark','pw'): allIn(s); return
    if not s.parked and s.place=='other' and (away(s) or s.hold):
        if s.hold:
            s.hold=0
            if s.sys: s.sys=0
            else: s.ours=1
        if F['ended'] and not s.voice: openVoice(s)
        else: bring(s); enter(s)
        return
    if not s.parked and s.hold: allIn(s); return
    if not s.parked and away(s) and not s.pocket: enter(s); return
    if not s.parked: return
    toggle(s,False); openVoice(s)
def mute(s):
    if s.parked:
        if F['truth'] and hears(s):
            s.hopen=0; s.ours=0; shut(s,setMute(s,1))
        return
    if s.hold:
        if F['reset'] and s.voice and s.place!='claude': s.sys=1
        return
    s.hold=1; r=setMute(s,1) if s.place=='claude' else 'blind'
    if (not s.ours or (F['truth'] and not off(s))) and r=='blind': s.sys=1
    s.watch=int(not s.ours and not s.sys)
def msg(s,bare):
    deaf=s.parked or rest(s) or s.hold or s.sys or s.ours or (s.voice and off(s))
    if not deaf and not away(s): return
    if bare or deaf: s.ask=1
    if not s.parked: own(s)
    if s.parked or rest(s): allIn(s); return
    if s.hold:
        s.hold=0
        if s.sys: s.sys=0
        else: s.ours=1
    if not s.voice and F['ended']: openVoice(s)
    claudePocket(s)
def look(s):
    if not s.parked: own(s)
    if s.parked or rest(s) or s.hold: allIn(s)
    elif s.place!='claude': claudePocket(s)
def settle(s):
    for _ in range(4):
        if s.watch and (s.parked or s.hold) and not s.ours and not s.sys:
            r=setMute(s,1)
            if s.ours: s.watch=0
            else: shut(s,r)
        if F['guard'] and (s.parked or s.hold) and not(s.parked and s.hopen) and s.voice and not s.ours and not s.sys and s.btn: shut(s,setMute(s,1))
        if vis(s) and s.ours and not s.parked and not s.hold: setMute(s,0)
        if vis(s):
            if F['reset'] and s.btn and s.seen==0 and s.ours and (s.hold or s.parked) and s.jb: setMute(s,1)
            s.seen=s.btn
            if F['truth'] and s.btn and s.ours and not s.hold:
                s.ours=0
                if s.parked: s.hopen=1; s.sys=0          # 人在 Rokid 那邊、自己到手機上按開：照他的
            if s.hold and s.btn and s.ours: s.hold=0; s.sys=0; s.ours=0; s.hopen=int(bool(s.parked))         # 他自己在手機上打開
            if (s.hold or s.parked==1) and not s.btn and not s.ours: s.ours=1; s.sys=0       # 說過靜音，那顆鈕本來就關著：當成是關那顆，系統的還給手機
            if not s.btn and not s.hold and not s.ours and not s.sys and not s.parked: s.hold=1; s.ours=1
        if s.place=='claude' and not s.voice: s.seen=None; s.hold=0; s.sys=0; s.ours=0
        if not s.voice and s.sys: s.sys=0; s.hold=0
        if s.sys and not s.hold and not s.parked: s.sys=0
        if s.sys and vis(s) and (s.hold or s.parked):
            r=setMute(s,1)
            if s.ours: s.sys=0
            elif F['sysbtn'] and not s.btn: s.sys=0; s.ours=1
        if s.place!='claude': s.pocket=0
def cmd(s,c):
    h=helper(s); cap=hears(s) and s.place=='claude' and not s.parked      # 看字幕
    if not(h or cap): return 'deaf'
    if c=='hey':
        if h: back(s)
        elif not s.pocket: enter(s)
    elif c=='rec':
        if h: unmute(s)
    elif c=='mute':
        if cap or away(s) or s.hold or (F['truth'] and s.parked): mute(s)
    elif c in('msgq','msg'):
        if h and not cap: msg(s,c=='msgq')
        elif cap:
            if s.pocket: s.ask=2 if c=='msgq' else s.ask
            elif c=='msgq': s.ask=1; claudePocket(s)
    elif c=='look':
        if h and not cap: look(s)
    elif c=='pocket':
        if s.parked or rest(s): allIn(s)
        elif cap: enter(s)
        elif not away(s) and not s.hold: pass
        elif s.place=='claude': enter(s)
        elif F['ended'] and not s.voice: allIn(s)
        elif s.place in('dark','pw'): claudePocket(s) if s.hold or F['leave'] else allIn(s)
        else: bring(s); enter(s)
    elif c=='leave':
        if s.parked==2:
            s.parked=1
            if F['leave']: mute(s)
        elif s.parked:
            if F['leave']: mute(s)
            return
        elif not(cap or away(s) or s.hold or rest(s)): return
        else:
            if s.place!='claude' and not F['leave']:
                if s.place=='pw': return
                s.place='claude'
            toggle(s,True)
def ev(s,e):
    if e=='tripout':
        if not s.parked: toggle(s,True)
    elif e=='tripin':
        if s.parked: toggle(s,False); openVoice(s)
    elif e=='rokid':        # 助理自己醒
        if not s.parked: toggle(s,True,True)
    elif e=='rokidend':
        if s.parked==2: toggle(s,False,True)
    elif e=='hand':         # 自己按 Claude 那顆鈕
        if vis(s): s.btn^=1
    elif e=='button':       # 通知／按鈕「叫 Claude」
        allIn(s)
    elif e=='restart':
        s.pocket=0
        pass
    elif e=='call':         # 電話來了又掛斷。響的時候 Claude 自己把麥克風關掉；它不在畫面上的時候不一定會關
        pre=hears(s)
        if s.sys:
            s.sys=0
            if not F['guard']: s.hold=0
            if s.place=='claude': s.btn=0
        elif pre: pass      # 響之前是開的，掛斷以後幫他開回來
    elif e=='hour':
        if s.sys and not s.parked and s.voice and not F['hour']: s.sys=0; s.hold=0
    elif e.startswith('go:'): s.jb=int(e=='go:claude' and s.place!='claude'); s.place=e[3:]; s.pocket=0 if s.place!='claude' else s.pocket
    elif e=='end': s.voice=0; s.btn=0
    elif e=='reset':        # 斷線重接：Claude 自己把麥克風打開，畫面不在那裡就看不到
        if s.voice and s.place!='claude': s.btn=1
OPEN=['hey','rec','msgq','msg','look','tripin','button']; NEU=['pocket','restart','hour','call']
CLOSE=['mute','tripout','leave','rokid']
EV=['tripout','tripin','rokid','rokidend','hand','button','restart','hour','call','go:claude','go:other','go:dark','go:pw','end','reset']
CMD=['hey','rec','mute','msgq','msg','look','pocket','leave']
def run(show=12):
    st=S(place='claude',voice=1,btn=1,seen=1,pocket=0); settle(st)
    seen={st.key():()}; q=deque([st]); bad={}
    while q:
        s=q.popleft(); path=seen[s.key()]
        for a in CMD+EV:
            t=s.copy(); t.ask=0; h0=hears(t); par=t.parked; pl=t.place; v0=t.voice
            r=None
            if a in CMD: r=cmd(t,a)
            else:
                if a in('tripin',) and not t.parked: continue
                if a in('tripout','rokid') and t.parked: continue
                if a=='rokidend' and t.parked!=2: continue
                if a=='hand' and not vis(t): continue
                if a=='button' and pl in('dark','pw'): continue
                ev(t,a)
            settle(t); p=None
            if a in OPEN and r!='deaf' and pl!='pw':
                if a=='rec' and (par or not v0): pass
                elif not hears(t): p='叫回來了麥克風沒開'
                elif a in('hey','msgq','tripin','button') and not(t.place=='claude' and t.pocket): p='沒有到口袋模式'
                elif a=='msgq' and t.ask!=2: p='沒有問傳給誰'
                elif t.parked: p='還在 Rokid 那邊'
            if a in CLOSE and hears(t): p='該關沒關'
            if a in NEU and pl!='pw' and hears(t) and not h0 and not s.ours and not(a=='pocket' and (par or not v0)): p='沒叫它開，自己開了'
            if a in NEU and h0 and not hears(t) : p='沒叫它關，自己關了'
            if a.startswith('go:') and hears(t) and not h0 and not s.ours: p='換畫面，麥克風自己開了'
            if a=='rokidend' and hears(t) and s.hold: p='說過靜音，助理結束自己開了'
            if a=='hand' and s.btn==0 and not hears(t): p='自己手按開了，還是聽不到'
            if a=='hand' and s.btn==1 and hears(t): p='自己手按關了，又開回來'
            if a=='go:claude' and s.place!='claude' and (s.hold or s.parked) and not s.hopen and hears(t): p='自己打開的，回來沒有再關'
            t.jb=0
            if r=='deaf': p='沒人在聽'
            if not hears(t) and not helper(t): p=(p or '')+'／之後沒人在聽'
            if p: bad.setdefault((a,p),[]).append((path,s.key()))
            k=t.copy(); k.ask=0
            if k.key() not in seen: seen[k.key()]=path+(a,); q.append(k)
    print('狀態',len(seen),'問題種類',len(bad),'次數',sum(map(len,bad.values())))
    for (a,p),l in sorted(bad.items(),key=lambda x:-len(x[1]))[:show]:
        path,k=min(l,key=lambda x:len(x[0])); print(f'  {a:8} {p}  {len(l)}次  最短：{" → ".join(path)} → {a}')
if __name__=='__main__':
    for k in F: F[k]=0
    print('現在的程式'); run(30)
    for k in F: F[k]=1
    print('補完以後'); run(30)
