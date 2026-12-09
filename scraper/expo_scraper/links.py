"""跨源同檔建議連結(suggestedLinks)。
只建議、不合併資料:錯誤合併(把 A 展日期蓋到 B 展)比重複顯示傷害大。
app 端用途:追蹤中的展(moc/twtc)出現指向 udn 的新連結 → 觸發「開賣了」提醒。
"""
from __future__ import annotations

from datetime import date

from .model import Exhibition, SuggestedLink
from .util import dates_overlap, title_similarity, today_taipei

SIM_THRESHOLD = 0.55


def build_links(exhibitions: list[Exhibition], today: date | None = None) -> list[SuggestedLink]:
    # 已下架、已閉展的不配:app 對追蹤展「新出現的 udn 連結」會發「開賣了」,
    # 已結束的展冒出新連結只會變成莫名其妙的通知(閉展的展現在不標 removedAt,要另外排除)
    today_iso = (today or today_taipei()).isoformat()
    active = [e for e in exhibitions if not e.removedAt and e.endDate >= today_iso]
    out = []
    for i, a in enumerate(active):
        for b in active[i + 1:]:
            if a.source == b.source:
                continue
            if not dates_overlap(a.startDate, a.endDate, b.startDate, b.endDate):
                continue
            sim = title_similarity(a.title, b.title)
            if sim >= SIM_THRESHOLD:
                out.append(SuggestedLink(idA=a.id, idB=b.id, confidence=round(sim, 2)))
    return out
