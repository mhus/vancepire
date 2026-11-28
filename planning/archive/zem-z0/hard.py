import json, sys, spike
from german import INTENTS
HARD = [
 ("refund?", "Ich will KEIN Geld zurück, sondern einfach ein funktionierendes Ersatzgerät.", "I do NOT want money back, just a working replacement device."),
 ("other/damaged", "Toll, schon wieder kaputt. Ganz großartige Qualität, danke auch.", "Great, broken again. Really fantastic quality, thanks a lot."),
 ("mixed", "Das Paket kam drei Wochen zu spät und dann war die Tasse auch noch zerbrochen.", "The parcel came three weeks late and then the mug was broken too."),
 ("not-cancel", "Ich überlege zu kündigen, aber erst mal wollte ich fragen, ob es Rabatte gibt.", "I'm thinking about cancelling, but first I wanted to ask whether there are discounts."),
 ("duplicate", "Abgebucht wurde 2x, bestellt hab ich aber nur einmal.", "It was debited 2x, but I only ordered once."),
 ("date", "Bestellt am 3. März, heute ist der 2. März – stimmt da was nicht?", "Ordered on March 3rd, today is March 2nd – is something wrong?"),
]
url, model, auth = spike.TARGETS[sys.argv[1]]
for tag, de, en in HARD:
    out=[]
    for t in (de,en):
        body={"model":model,"state":{"message":t},"questions":{
          "intent":{"type":"choice","instructions":"Which intent best matches the customer `message`?","criteria":INTENTS},
          "wants_refund":{"type":"noul","instructions":"Does the customer want their money back?"},
          "anger":{"type":"score","instructions":"How angry is the customer?","criteria":["calm","annoyed","furious"]}}}
        r=spike.post(url,body,auth); a=r["body"]["answers"]
        out.append(f'{a["intent"]["choice"]}({a["intent"]["confidence"]:.2f}) refund={a["wants_refund"]["noul"]:.2f} anger={a["anger"]["score"]:.2f}')
    print(f"{tag:14} DE {out[0]}\n{'':14} EN {out[1]}")
