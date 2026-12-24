#!/usr/bin/env python3
"""The three looks: each must do the whole job. The real page and the app's core, against the fake TV.

    python3 tests/test_looks.py                    screenshots go to tests/.build/shots
"""
import json, time

from playwright.sync_api import sync_playwright

import rig
from rig import SHOTS, check, tv

rig.start_fake_tv()
rig.settings()
app = rig.start(rig.java_client())
YT="111299001912"; errs=[]
try:
  with sync_playwright() as p:
    b=rig.browser(p)
    def page(w=390,h=844,dark=True,look=None,dsf=2,**extra):
        c=b.new_context(viewport={"width":w,"height":h},device_scale_factor=dsf,has_touch=True,is_mobile=True,color_scheme="dark" if dark else "light")
        if look: c.add_init_script("if(!localStorage.tvlook)localStorage.tvlook=%s"%json.dumps(json.dumps({"look":look,"told":True,**extra})))
        pg=c.new_page(); pg.on("pageerror",lambda e:errs.append(str(e))); pg.goto("http://127.0.0.1:8767/")
        if rig.phone_font(): pg.add_style_tag(content=rig.phone_font())
        return pg
    def until(pg,cond,s=12):
        end=time.monotonic()+s
        while time.monotonic()<end:
            if cond(): return True
            pg.wait_for_timeout(100)
        return False
    def ready(pg): return until(pg,lambda:"ok" in pg.get_attribute("#dot","class"),15)
    def keys(pg,fn,wait=600):
        tv(reset=1); fn(); pg.wait_for_timeout(wait); return tv()["log"]
    def shot(pg,n): pg.wait_for_timeout(350); pg.screenshot(path=f"{SHOTS}/look-{n}.png")
    tv(reset=1,forget=1,mode="ignore",app=YT)
    print("--- choosing a look")
    pg=page(); check("starts in One UI and connects",ready(pg) and pg.evaluate("document.documentElement.dataset.look")=="a")
    check("says once that there are looks to choose",until(pg,lambda:"three looks" in pg.inner_text("#toast"),4),pg.inner_text("#toast"))
    pg.click("#brand"); pg.wait_for_timeout(500); shot(pg,"picker")
    for k in "bca":
        pg.click(f".look[data-look={k}]"); pg.wait_for_timeout(150)
        check(f"tapping {k} changes it at once",pg.evaluate("document.documentElement.dataset.look")==k)
    pg.click("#sheetClose"); pg.wait_for_timeout(400); pg.evaluate("showTab('more')"); pg.click("[data-sheet=tv]"); pg.wait_for_timeout(500); check("TV and settings opens at the TV part",pg.evaluate("document.querySelector('#tvpart').getBoundingClientRect().top-document.querySelector('#sheet').getBoundingClientRect().top")<80 or pg.evaluate("(s=>s.scrollTop+s.clientHeight>=s.scrollHeight-2)(document.querySelector('#sheet'))")); shot(pg,"settings"); pg.evaluate("document.querySelector('#sheet').scrollTop=0")
    pg.click(".look[data-look=c]"); pg.click("#sheetClose"); pg.reload(); ready(pg)
    check("the choice is remembered",pg.evaluate("document.documentElement.dataset.look")=="c")
    check("and the hint isn't repeated","three looks" not in pg.inner_text("#toast")); pg.context.close()
    tone=lambda pg:pg.evaluate("document.documentElement.dataset.tone"); bg=lambda pg:pg.evaluate("getComputedStyle(document.body).backgroundColor")
    pg=page(dark=False,look="a"); ready(pg); check("One UI follows the phone: light",tone(pg)=="light",tone(pg)); until(pg,lambda:"YouTube" in pg.inner_text("#tvsub"),14); shot(pg,"a-light")
    pg.emulate_media(color_scheme="dark"); pg.wait_for_timeout(200); check("...and dark, while open",tone(pg)=="dark" and bg(pg)=="rgb(0, 0, 0)",bg(pg))
    pg.click("#brand"); pg.click("#tone button:nth-child(2)"); check("can be fixed to light",tone(pg)=="light"); pg.context.close()
    for k,name in (("a","One UI"),("b","Smart Remote"),("c","Swipe")):
        print("---",name); tv(reset=1,app=YT); pg=page(look=k); check(f"{name}: connects",ready(pg))
        R="#pane-remote "
        for key,where in (("KEY_VOLUP",R),("KEY_VOLDOWN",R),("KEY_MUTE",R),("KEY_RETURN",R),("KEY_HOME",R)):
            g=keys(pg,lambda:pg.click(f"{where}[data-key={key}]",position={"x":20,"y":20}),350); check(f"{name}: {key} sent once",g==[key],g)
        keys(pg,lambda:pg.click(R+"[data-key=KEY_MUTE]"))
        if k!="c":
            r=pg.locator(R+".ring").bounding_box(); cx,cy,q=r["x"]+r["width"]/2,r["y"]+r["height"]/2,r["width"]*.36
            for key,x,y in (("KEY_UP",0,-q),("KEY_RIGHT",q,0),("KEY_DOWN",0,q),("KEY_LEFT",-q,0),("KEY_ENTER",0,0)):
                g=keys(pg,lambda:pg.mouse.click(cx+x,cy+y),350); check(f"{name}: ring {key}",g==[key],g)
            g=keys(pg,lambda:pg.click("[data-key=KEY_SOURCE]:visible"),350); check(f"{name}: Input",g==["KEY_SOURCE"],g)
        else:
            t=pg.locator("#touch").bounding_box(); cx,cy=t["x"]+t["width"]/2,t["y"]+t["height"]/2
            def swipe(dx,dy,steps=10,hold=0):
                pg.mouse.move(cx-dx/2,cy-dy/2); pg.mouse.down(); pg.mouse.move(cx+dx/2,cy+dy/2,steps=steps); pg.wait_for_timeout(hold); pg.mouse.up()
            for key,dx,dy in (("KEY_RIGHT",50,4),("KEY_LEFT",-50,3),("KEY_UP",2,-50),("KEY_DOWN",-3,50)):
                g=keys(pg,lambda:swipe(dx,dy)); check(f"Swipe: short swipe = one {key}",g==[key],g)
            g=keys(pg,lambda:swipe(180,6,30)); check("Swipe: a longer swipe goes further",2<=len(g)<=4 and set(g)=={"KEY_RIGHT"},g)
            g=keys(pg,lambda:swipe(0,60,8,1500)); check("Swipe: resting the finger keeps going",len(g)>=4 and set(g)=={"KEY_DOWN"},g)
            n=len(tv()["log"]); pg.wait_for_timeout(700); check("Swipe: stops when the finger lifts",len(tv()["log"])==n,tv()["log"])
            g=keys(pg,lambda:pg.mouse.click(cx,cy)); check("Swipe: tap = OK",g==["KEY_ENTER"],g)
            g=keys(pg,lambda:pg.mouse.click(cx,t["y"]+36)); check("Swipe: tapping an arrow = that arrow",g==["KEY_UP"],g)
            l=pg.locator("#rail").bounding_box(); x=l["x"]+l["width"]/2; y=l["y"]+l["height"]*.75
            def drag(): pg.mouse.move(x,y); pg.mouse.down(); pg.mouse.move(x,y-40,steps=10); pg.wait_for_timeout(200); pg.mouse.up()
            v=int(pg.inner_text("#rail output")); g=keys(pg,drag,900); check("Swipe: dragging the volume strip up",g and set(g)=={"KEY_VOLUP"},g)
            check("Swipe: shows the TV's real volume",int(pg.inner_text("#rail output"))==v+len(g),(v,g,pg.inner_text("#rail output")))
            check("Swipe: names the app on the TV",until(pg,lambda:pg.inner_text("#tvname")=="YouTube",12),pg.inner_text("#tvname"))
        until(pg,lambda:"YouTube" in pg.inner_text(".top") or k=="b",12); until(pg,lambda:pg.locator("#apps .tile").count()>3,8); pg.wait_for_timeout(900); shot(pg,k)
        for t in ("type","apps","more"):
            pg.click(f"[data-tab={t}]:visible >> nth=0"); pg.wait_for_timeout(250); check(f"{name}: opens {t}",pg.is_visible(f"#pane-{t}")); 
            if t=="type": until(pg,lambda:pg.inner_text("#kbTitle")=="YouTube",8)
            if t=="apps": check(f"{name}: official icons, app on screen marked",pg.locator("#apps .mark img").count()>=5 and pg.locator("#apps small:visible").count()==1,(pg.locator("#apps .mark img").count(),pg.locator("#apps small:visible").count()))
            shot(pg,f"{k}-{t}")
            if t=="more": g=keys(pg,lambda:pg.click("#pane-more [data-key=KEY_5]"),350); check(f"{name}: numbers",g==["KEY_5"],g)
            check(f"{name}: back to the remote",pg.evaluate("window.__tvBack()") and pg.is_visible("#pane-remote"))
        # TV off: big Power, then back
        tv(net="off"); check(f"{name}: TV off is shown",until(pg,lambda:"Off" in pg.inner_text("#tvsub"),14),pg.inner_text("#tvsub")); shot(pg,f"{k}-off")
        pg.click("[data-power]:visible >> nth=0"); check(f"{name}: Power wakes it",until(pg,lambda:"Waking" in pg.inner_text("#tvsub"),6),pg.inner_text("#tvsub")); shot(pg,f"{k}-waking")
        tv(net="on"); check(f"{name}: arrows are back when the TV is",ready(pg) and until(pg,lambda:pg.is_visible("#touch" if k=="c" else R+".ring"),6))
        pg.context.close()
    print("--- sizes")
    for w,h in ((360,640),(360,740),(384,832),(412,915)):
        for k in "abc":
            pg=page(w,h,look=k,dsf=1); ready(pg); until(pg,lambda:pg.locator("#apps .tile").count()>3,8); pg.wait_for_timeout(200)
            m=pg.evaluate("""()=>{const M=document.querySelector('main'),out=[];const vw=innerWidth,vh=innerHeight;
              for(const e of document.querySelectorAll('#pane-remote button,.top button')){const r=e.getBoundingClientRect();if(!r.width)continue;if(r.left<-1||r.right>vw+1||r.bottom>vh+1)out.push(e.ariaLabel+' off screen');if(Math.min(r.width,r.height)<40)out.push(e.ariaLabel+' small '+Math.round(r.width)+'x'+Math.round(r.height));}
              return [M.scrollHeight-M.clientHeight,out]}""")
            check(f"{w}x{h} {k}: all keys on one screen, big enough",m[0]<=1 and not m[1],m); pg.screenshot(path=f"{SHOTS}/size-{k}-{w}x{h}.png"); pg.context.close()
    pg=page(360,420,look="a",dsf=1); ready(pg); pg.evaluate("showTab('type')"); pg.wait_for_timeout(300); r=pg.locator("#txt").bounding_box(); check("with the phone keyboard open the text box is in view",r["y"]+r["height"]<420,r); pg.screenshot(path=f"{SHOTS}/size-type-keyboard.png")
    check("no page errors",not errs,errs); b.close()
finally:
    app.kill()
rig.finish()
