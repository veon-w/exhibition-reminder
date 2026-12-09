"""文化部展覽 API(iCulture 開放資料)。免金鑰 JSON。"""
from __future__ import annotations

import re
from datetime import timedelta

import requests

from ..model import Exhibition
from ..util import (extract_city, guess_city, slash_date_to_iso, strip_html, today_taipei,
                    truncate)

API = "https://cloud.culture.tw/frontsite/trans/SearchShowAction.do"
SITE = "https://cloud.culture.tw"
CATEGORY_NAMES = {"6": "展覽", "17": "演唱會", "1": "音樂"}
STALE_DAYS = 7  # 來源偶爾殘留已閉展資料,閉展超過 7 天的直接濾掉


def fetch(session: requests.Session, categories: list[str] | None = None) -> list[Exhibition]:
    out: list[Exhibition] = []
    cutoff = (today_taipei() - timedelta(days=STALE_DAYS)).isoformat()
    for cat in categories or ["6"]:
        r = session.get(API, params={"method": "doFindTypeJ", "category": cat}, timeout=60)
        r.raise_for_status()
        for e in r.json():
            out.extend(_parse_one(e, cat, cutoff))
    return out


def _parse_one(e: dict, cat: str, cutoff: str) -> list[Exhibition]:
    try:
        start = slash_date_to_iso(e["startDate"])
        end = slash_date_to_iso(e["endDate"])
    except (KeyError, ValueError):
        return []
    if end < cutoff:
        return []
    show = (e.get("showInfo") or [{}])[0]
    address = (show.get("location") or "").strip()
    organizer = (e.get("showUnit") or "").strip() or "、".join(e.get("masterUnit") or [])

    def _f(v):
        try:
            return float(v)
        except (TypeError, ValueError):
            return None

    def _hhmm(v):
        m = re.search(r"(\d{2}:\d{2}):\d{2}$", v or "")
        return m.group(1) if m else ""

    open_t, close_t = _hhmm(show.get("time")), _hhmm(show.get("endTime"))
    if open_t == "00:00" and close_t == "00:00":  # 兩個都 00:00 = 來源沒填
        open_t = close_t = ""

    venue = (show.get("locationName") or "").strip()
    return [Exhibition(
        id=f"moc:{e['UID']}",
        source="moc",
        sourceId=e["UID"],
        title=(e.get("title") or "").strip(),
        startDate=start,
        endDate=end,
        venueName=venue,
        address=address,
        # 地址常從區名開始(「中正區…」);場館名稱有時帶縣市(「八德區(桃園市)」)
        city=extract_city(address) or extract_city(venue) or guess_city(venue),
        lat=_f(show.get("latitude")),
        lng=_f(show.get("longitude")),
        organizer=organizer,
        category=CATEGORY_NAMES.get(cat, cat),
        priceText=(show.get("price") or "").strip(),
        # 來源的 onSales 意思是「有沒有售票」(收費展),不是「開賣了沒」。照抄會讓 app 在
        # N→Y 時誤發「開賣了」,所以一律 UNKNOWN;票價資訊仍在 priceText。
        onSales="UNKNOWN",
        openTime=open_t,
        closeTime=close_t,
        ticketUrl=(e.get("webSales") or "").strip(),
        officialUrl=(e.get("sourceWebPromote") or "").strip(),
        imageUrl=_image_url(e.get("imageUrl")),
        descriptionShort=truncate(strip_html(e.get("descriptionFilterHtml") or "")),
    )]


_DOUBLE_PREFIX_RE = re.compile(r"^https?://[^/]*?(https?://.+)$")


def _image_url(raw) -> str:
    """來源常把完整網址又接在站台前綴後面:https://cloud.culture.twhttps://cloud.culture.tw/…
    只處理「主機名稱後面緊接著 http」這種重複前綴,查詢字串裡帶網址的正常連結不動;
    相對路徑補上站台。"""
    u = (raw or "").strip()
    m = _DOUBLE_PREFIX_RE.match(u)
    if m:
        u = m.group(1)
    if u.startswith("//"):
        return "https:" + u
    if u.startswith("/"):
        return SITE + u
    return u
