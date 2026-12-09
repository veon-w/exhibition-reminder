"""世貿/南港展覽館檔期表(twtc.com.tw)。
ASP.NET WebForms:先 GET 拿 __VIEWSTATE,再對 年 × 季 postback。
表格欄位:[檔期, 展名(+more連結), 主辦, 電話, 場地]。日期無年份,年份取自 ddlYear。

身分:每列的 more 連結帶站內 id(exhibition_more.aspx?id=30741),改名、改期都不會變,
所以 sourceId 用它。舊資料的 id 是「展名+起日」的雜湊,reconcile 會把它們對回舊 id。
"""
from __future__ import annotations

import re
from datetime import timedelta

import requests
from bs4 import BeautifulSoup

from ..model import Exhibition
from ..util import parse_md_period, today_taipei, twtc_legacy_id

URL = "https://www.twtc.com.tw/exhibition.aspx"
VENUE_CITY = "臺北市"  # 世貿一館 / 南港展覽館皆在台北
VENUE_ADDRESS = {
    "世貿一館": "臺北市信義區信義路五段5號",
    "南港展覽館1館": "臺北市南港區經貿二路1號",
    "南港展覽館2館": "臺北市南港區經貿二路2號",
}
# 要抓的最早日期 = 今天往前這麼多天(和 reconcile 的閉展保留期一致)。
# 這樣 1 月時仍會抓前一年第 4 季,跨年的展(12/31~1/4)不會在展期中被當成下架。
LOOKBACK_DAYS = 30
MORE_ID_RE = re.compile(r"exhibition_more\.aspx\?[^\"'\s>]*?\bid=(\d+)", re.I)
# 多館展的場地欄會把館名直接黏在一起:「南港展覽館2館南港展覽館1館」
_VENUE_TOKEN_RE = re.compile(r"世貿[一二三]館|南港展覽館\s*[12]\s*館")


def fetch(session: requests.Session) -> list[Exhibition]:
    r = session.get(URL, timeout=60)
    r.raise_for_status()
    soup = BeautifulSoup(r.text, "html.parser")

    years_available = {o["value"] for o in soup.select("#body_ddlYear option")}
    today = today_taipei()
    targets = _quarters_to_fetch(today, years_available)
    if not targets:
        raise RuntimeError(f"ddlYear 找不到需要的年份(今天 {today}),頁面選項={sorted(years_available)}")

    seen: dict[str, Exhibition] = {}
    state = _hidden_fields(soup)
    for year, quarter in targets:
        page = _postback(session, state, str(year), str(quarter))
        psoup = BeautifulSoup(page, "html.parser")
        state = _hidden_fields(psoup)  # postback 後 VIEWSTATE 會更新
        for ex in _parse_rows(psoup, year, quarter):
            seen.setdefault(ex.id, ex)  # 跨季的展兩季都會列,取先出現者
    return list(seen.values())


def _quarters_to_fetch(today, years_available: set[str]) -> list[tuple[int, int]]:
    """從「今天往前 LOOKBACK_DAYS 天」所在的季,到明年第 4 季;頁面沒有的年份跳過。"""
    first = today - timedelta(days=LOOKBACK_DAYS)
    start = (first.year, (first.month - 1) // 3 + 1)
    out = []
    for year in range(first.year, today.year + 2):
        if str(year) not in years_available:
            continue
        for quarter in (1, 2, 3, 4):
            if (year, quarter) >= start:
                out.append((year, quarter))
    return out


def _hidden_fields(soup: BeautifulSoup) -> dict:
    out = {}
    for name in ("__VIEWSTATE", "__VIEWSTATEGENERATOR", "__EVENTVALIDATION"):
        el = soup.find("input", {"name": name})
        out[name] = el["value"] if el else ""
    return out


def _postback(session: requests.Session, state: dict, year: str, quarter: str) -> str:
    data = {
        **state,
        "__EVENTTARGET": "ctl00$body$ddlMoth",
        "ctl00$body$ddlYear": year,
        "ctl00$body$ddlMoth": quarter,
    }
    r = session.post(URL, data=data, timeout=60)
    r.raise_for_status()
    return r.text


def _split_venues(text: str) -> list[str]:
    tokens = [re.sub(r"\s+", "", t) for t in _VENUE_TOKEN_RE.findall(text)]
    if len(tokens) > 1 and "".join(tokens) == re.sub(r"[\s、,,/]+", "", text):
        return list(dict.fromkeys(tokens))
    return [p for p in re.split(r"\s*[、,,/]\s*", text) if p] or ([text] if text else [])


def _site_id(cell) -> str:
    for a in cell.find_all("a", href=True):
        m = MORE_ID_RE.search(a["href"])
        if m:
            return m.group(1)
    return ""


def _parse_rows(soup: BeautifulSoup, year: int, quarter: int | None = None) -> list[Exhibition]:
    out = []
    for tr in soup.select("tr"):
        cells = tr.find_all("td")
        if len(cells) < 5:
            continue
        period = cells[0].get_text(strip=True)
        if not re.match(r"\d{1,2}/\d{1,2}", period):
            continue
        title = re.sub(r"\s*more\s*$", "", " ".join(cells[1].get_text().split()), flags=re.I).strip()
        link = cells[1].find("a", href=True)
        official = ""
        if link and link["href"].startswith("http"):
            official = link["href"]
        try:
            start, end = parse_md_period(period, year, quarter)
        except ValueError:
            continue
        venues = _split_venues(cells[4].get_text("、", strip=True))
        # 沒有站內 id 的列(連結缺漏)退回舊的雜湊鍵,行為和以前一樣
        source_id = _site_id(cells[1]) or twtc_legacy_id(title, start)
        out.append(Exhibition(
            id=f"twtc:{source_id}",
            source="twtc",
            sourceId=source_id,
            title=title,
            startDate=start,
            endDate=end,
            venueName="、".join(venues),
            address=VENUE_ADDRESS.get(venues[0], "") if venues else "",
            city=VENUE_CITY,
            organizer=cells[2].get_text("、", strip=True),
            category="商展",
            onSales="UNKNOWN",  # 檔期表無售票資訊(多為換證入場),R3 不適用
            officialUrl=official,
        ))
    return out
