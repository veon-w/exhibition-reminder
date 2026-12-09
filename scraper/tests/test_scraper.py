"""fixture 全部來自真實網站回應(三源為 2026-08-05,ff/cwt 為 2026-08-15)。"""
import json
from datetime import timedelta
from pathlib import Path

import pytest

from expo_scraper.links import build_links
from expo_scraper.model import Exhibition
from expo_scraper.reconcile import _exhibition_from_prev, reconcile
from expo_scraper.sources import cwt as cwt_src
from expo_scraper.sources import ff as ff_src
from expo_scraper.sources.moc import _image_url, _parse_one
from expo_scraper.sources.twtc import _parse_rows, _quarters_to_fetch, _split_venues
from expo_scraper.sources.udn import QINFO_RE, _parse_cards, _parse_sale_dt
from expo_scraper.util import (core_title, extract_city, guess_city, parse_md_period,
                               title_similarity, today_taipei, twtc_legacy_id)

FIX = Path(__file__).parent / "fixtures"


# ---------- util ----------

def test_extract_city_moc_weird_address():
    # 真實格式:郵遞區號夾中間、縣市重複
    assert extract_city("臺中市40453 臺中市北區館前路一號") == "臺中市"
    assert extract_city("台北市信義區信義路五段5號") == "臺北市"  # 台→臺
    assert extract_city("松山文創園區 5號倉庫") == ""


def test_guess_city_venue_hints():
    # 場地不含縣市名 → 靠場館關鍵字推斷(地區篩選要用)
    assert guess_city("松山文創園區 5號倉庫") == "臺北市"
    assert guess_city("駁二藝術特區 P3倉庫") == "高雄市"
    assert guess_city("臺北流行音樂中心 文化館 4~6樓") == "臺北市"
    assert guess_city("完全不認識的場地") == ""
    assert guess_city("臺中市某某展館") == "臺中市"  # 有縣市名優先


def test_parse_md_period_cross_year():
    assert parse_md_period("12/31 ~ 01/04", 2026) == ("2026-12-31", "2027-01-04")
    assert parse_md_period("07/03 ~ 07/06", 2026) == ("2026-07-03", "2026-07-06")
    # 第 4 季的表:結束日在下一年
    assert parse_md_period("12/31 ~ 01/04", 2026, 4) == ("2026-12-31", "2027-01-04")
    # 第 1 季的表列出跨年展:開始日一定是前一年(第 1 季不可能有同年 12 月開始的展)
    assert parse_md_period("12/31 ~ 01/04", 2027, 1) == ("2026-12-31", "2027-01-04")


def test_core_title_ignores_year():
    assert core_title("2026【唱 我們的歌】") == core_title("2027【唱 我們的歌】")
    assert core_title("115年度館藏特展") == core_title("116年度館藏特展")
    assert core_title("埃及之王") != core_title("埃及木乃伊")


def test_title_similarity():
    assert title_similarity("埃及木乃伊—永生傳說", "埃及木乃伊-永生傳說") == 1.0
    assert title_similarity("完全不同的展", "埃及木乃伊") < 0.3


# ---------- 三源解析 ----------

def test_moc_parse():
    data = json.loads((FIX / "moc.json").read_text(encoding="utf-8"))
    exs = [x for e in data for x in _parse_one(e, "6", "2026-07-29")]
    assert len(exs) >= 400
    e = exs[0]
    assert e.id.startswith("moc:") and e.startDate <= e.endDate
    # 開閉館時間:大多數有值(09:00 等),無資訊(00:00-00:00)則為空字串
    with_hours = [x for x in exs if x.openTime]
    assert len(with_hours) > len(exs) * 0.9
    assert all(len(x.openTime) == 5 and ":" in x.openTime for x in with_hours)
    # 來源的 onSales 是「有沒有售票」,不是「開賣了沒」→ 一律 UNKNOWN,免得 app 誤發「開賣了」
    assert all(x.onSales == "UNKNOWN" for x in exs)
    # 殭屍資料被濾掉:全部 endDate >= cutoff
    assert all(x.endDate >= "2026-07-29" for x in exs)
    # 圖片網址:沒有重複前綴(https://cloud.culture.twhttps://…)
    imgs = [x.imageUrl for x in exs if x.imageUrl]
    assert imgs and all(u.startswith("https://") and u.count("http") == 1 for u in imgs)


def test_moc_image_url_repair():
    doubled = "https://cloud.culture.twhttps://cloud.culture.tw/e_new_upload/a.jpg"
    assert _image_url(doubled) == "https://cloud.culture.tw/e_new_upload/a.jpg"
    assert _image_url(" https://cloud.culture.tw/a.jpg ") == "https://cloud.culture.tw/a.jpg"
    assert _image_url("/e_new_upload/a.jpg") == "https://cloud.culture.tw/e_new_upload/a.jpg"
    assert _image_url(None) == ""
    # 查詢字串裡帶網址的正常連結不能被切掉
    assert _image_url("https://x.tw/img?u=https://y.tw/a.jpg") == "https://x.tw/img?u=https://y.tw/a.jpg"


def test_twtc_parse():
    from bs4 import BeautifulSoup
    soup = BeautifulSoup((FIX / "twtc.html").read_text(encoding="utf-8"), "html.parser")
    # 頁面有 4 個表:總表(5欄,含場地)+ 3 個依場館分頁的重複子表(4欄)。
    # 只解析 5 欄總表;fixture(2026 Q3)總表 44 筆 = 三個子表合計,無漏抓。
    exs = _parse_rows(soup, 2026)
    assert len(exs) == 44
    assert all(e.city == "臺北市" for e in exs)
    assert all("more" not in e.title.lower()[-6:] for e in exs)  # more 連結字樣已清除
    # sourceId 是 more 連結的站內 id(改名、改期都不變),不再是標題雜湊
    first = next(e for e in exs if e.title == "2026台北烈酒暨白色酒展")
    assert first.sourceId == "30741" and first.id == "twtc:30741"
    assert all(e.sourceId.isdigit() for e in exs)
    assert len({e.id for e in exs}) == 44


def test_twtc_split_glued_venues():
    assert _split_venues("南港展覽館2館南港展覽館1館") == ["南港展覽館2館", "南港展覽館1館"]
    assert _split_venues("世貿一館南港展覽館2館南港展覽館1館") == ["世貿一館", "南港展覽館2館", "南港展覽館1館"]
    assert _split_venues("世貿一館") == ["世貿一館"]
    assert _split_venues("台北國際會議中心") == ["台北國際會議中心"]


def test_twtc_quarters_cover_lookback_and_next_year():
    from datetime import date
    years = {"2025", "2026", "2027", "2028"}
    # 12 月:本季到明年第 4 季,已過的季度不抓(保留期外的舊展不會再被帶回來)
    assert _quarters_to_fetch(date(2026, 12, 10), years) == [
        (2026, 4), (2027, 1), (2027, 2), (2027, 3), (2027, 4)]
    # 1 月初仍抓前一年第 4 季:跨年展(12/31~1/4)不會在展期中被當成下架
    assert _quarters_to_fetch(date(2027, 1, 5), years)[0] == (2026, 4)
    # 頁面沒有的年份跳過
    assert _quarters_to_fetch(date(2027, 1, 5), {"2027"})[0] == (2027, 1)


def test_udn_parse():
    data = json.loads((FIX / "udn_api.json").read_text(encoding="utf-8"))
    exs = _parse_cards(data["d"]["ReturnData"]["script"], "展覽")
    assert len(exs) == 6
    e = next(x for x in exs if x.sourceId == "N23SE92T")
    assert e.startDate == "2022-09-01" and e.endDate == "2030-12-31"
    assert "NT" in e.priceText          # 票價在 yd_card-price
    assert "臺北流行音樂中心" in e.venueName
    assert e.onSales == "Y" and "PRODUCT_ID=N23SE92T" in e.ticketUrl


def test_udn_sale_dt_patterns():
    # QINFO 真實格式未驗證過,多 pattern 防禦(見 udn.py docstring)
    assert _parse_sale_dt("2026/08/08 12:00").isoformat() == "2026-08-08T12:00:00"
    assert _parse_sale_dt("2026/08/08 12:00:00").isoformat() == "2026-08-08T12:00:00"
    assert _parse_sale_dt("2026-08-08T12:00").isoformat() == "2026-08-08T12:00:00"
    assert _parse_sale_dt("2026/08/08").isoformat() == "2026-08-08T00:00:00"
    assert _parse_sale_dt("八月八日中午") is None  # 對不上 → None,不炸


def test_udn_qinfo_regex():
    assert QINFO_RE.search(
        '<input type="hidden" id="ctl00_ContentPlaceHolder1_QINFO" value="2026/08/08 12:00" />'
    ).group(1) == "2026/08/08 12:00"
    # 無 value 屬性(已開賣的實際樣態)→ 不匹配,視同空
    assert QINFO_RE.search('<input id="ctl00_ContentPlaceHolder1_QINFO" />') is None


# ---------- 同人場(ff / cwt) ----------

def _ff_parse(fixture: str, category: str):
    from bs4 import BeautifulSoup
    soup = BeautifulSoup((FIX / fixture).read_text(encoding="utf-8"), "html.parser")
    blocks = soup.select("div.activity-info")
    return [x for x in (ff_src._parse(b, category) for b in blocks) if x]


def test_ff_doujin_parse():
    exs = _ff_parse("ff_doujin.html", "同人展")
    assert len(exs) == 5
    ff47 = next(e for e in exs if "47" in e.title)
    # 三天活動:展期取最早~最晚,開放時間取第一天
    assert (ff47.startDate, ff47.endDate) == ("2026-08-21", "2026-08-23")
    assert ff47.openTime == "10:30" and ff47.closeTime == "17:00"
    assert ff47.venueName == "花博公園爭艷館"        # 括號內的地址已切開
    assert ff47.address == "台北市中山區玉門街一號"
    assert ff47.city == "臺北市"
    assert ff47.category == "同人展" and ff47.id.startswith("ff:")
    assert "同人誌即售會" in ff47.descriptionShort
    # 場地沒寫地址的(駁二)靠場館關鍵字推縣市
    bq = next(e for e in exs if "駁二" in e.venueName)
    assert bq.city == "高雄市" and bq.address == ""
    # PF44 用的是另一種冒號(︰)排版,一樣要吃得下
    pf44 = next(e for e in exs if e.title.startswith("Petit Fancy") and "44" in e.title)
    assert pf44.openTime == "10:30" and pf44.closeTime == "17:00"


def test_ff_concert_parse():
    exs = _ff_parse("ff_concert.html", "演唱會")
    assert len(exs) == 5
    e = next(x for x in exs if x.title.startswith("PERSONA"))
    assert e.startDate == e.endDate == "2026-10-10"
    assert e.category == "演唱會"
    # 「16:00 OPEN / 17:00 START」不是開放時間,不能被當成開閉館
    assert e.openTime == "" and e.closeTime == ""
    assert e.city == "新北市"


def test_cwt_parse():
    from bs4 import BeautifulSoup
    soup = BeautifulSoup((FIX / "cwt.html").read_text(encoding="utf-8"), "html.parser")
    exs = [x for x in (cwt_src._parse(b) for b in soup.select("div.activity")) if x]
    assert len(exs) == 5
    e = next(x for x in exs if x.sourceId == "170")
    assert e.id == "cwt:170"                       # 站方數字 id,改名改期都不會變
    assert e.title == "CWT-74 台灣同人誌販售會(台北場)"   # 原字串只有【CWT-74】(台北場)
    assert (e.startDate, e.endDate) == ("2026-12-12", "2026-12-13")
    assert e.city == "臺北市" and "台灣大學綜合體育館" in e.venueName
    assert e.officialUrl.startswith("https://www.comicworld.com.tw/Act")
    assert e.imageUrl.startswith("https://www.comicworld.com.tw/")
    assert all(x.category == "同人展" for x in exs)


def test_cwt_date_formats():
    d = cwt_src._parse_days
    assert [x.isoformat() for x in d("2026年8月29 / 30日")] == ["2026-08-29", "2026-08-30"]
    assert [x.isoformat() for x in d("2026年8月31 / 9月1日")] == ["2026-08-31", "2026-09-01"]
    assert [x.isoformat() for x in d("2026年12月31 / 1月1日")] == ["2026-12-31", "2027-01-01"]
    assert [x.isoformat() for x in d("2027年2月13日")] == ["2027-02-13"]
    assert d("日期另行公告") == []                  # 對不上 → 空,由呼叫端跳過


# ---------- reconciliation ----------

def _twtc(id_, title, start, end):
    return Exhibition(id=id_, source="twtc", sourceId=id_.split(":")[1], title=title,
                      startDate=start, endDate=end)


# reconcile 內部用 today_taipei() 讀系統日期來決定保留期,所以測試的檔期必須
# 相對「今天」而不是寫死常數 —— 寫死的話日子一過就會被 KEEP_ENDED_DAYS 濾掉,
# 測試會在某天無聲地開始失敗(2026-10 就發生過一次)。
_TODAY = today_taipei()


def _day(offset):
    return (_TODAY + timedelta(days=offset)).isoformat()


# now_iso 也必須是「現在」。removedAt 會被當成移除時間再加 KEEP_REMOVED_DAYS 天保留,
# 傳一個過去的時間戳會讓項目一進來就被判定過期而直接消失。
_NOW_ISO = f"{_TODAY.isoformat()}T08:00:00+08:00"


def test_reconcile_rename_keeps_old_id():
    """展名微調 → hash 變 → 必須沿用舊 id,訂閱才不會丟。"""
    prev = [_twtc("twtc:aaa", "2026台北國際旅展", _day(30), _day(33)).to_dict()]
    fresh = [_twtc("twtc:bbb", "2026 台北國際旅展 ITF", _day(31), _day(34))]
    out = reconcile(fresh, prev, {"twtc"}, _NOW_ISO)
    assert len(out) == 1 and out[0].id == "twtc:aaa"
    assert out[0].title == "2026 台北國際旅展 ITF"  # 資料用新的,id 用舊的


def test_reconcile_removed_marked_not_deleted():
    prev = [_twtc("twtc:aaa", "某展", _day(20), _day(25)).to_dict()]
    out = reconcile([], prev, {"twtc"}, _NOW_ISO)
    assert len(out) == 1 and out[0].removedAt is not None


def test_reconcile_failed_source_untouched():
    """該源本次抓失敗 → 不做移除判定,原樣沿用。"""
    prev = [_twtc("twtc:aaa", "某展", _day(20), _day(25)).to_dict()]
    out = reconcile([], prev, set(), _NOW_ISO)
    assert len(out) == 1 and out[0].removedAt is None


def test_reconcile_old_ended_dropped():
    prev = [_twtc("twtc:old", "早就結束的展", _day(-400), _day(-395)).to_dict()]
    out = reconcile([], prev, {"twtc"}, _NOW_ISO)
    assert out == []


def test_reconcile_ended_within_grace_kept():
    """閉展未滿 KEEP_ENDED_DAYS 天仍保留(保留期邊界)。
    已閉展而被來源濾掉是正常結束,不是下架:removedAt 不設,app 才不會亮「來源已移除」。"""
    prev = [_twtc("twtc:recent", "剛結束的展", _day(-40), _day(-10)).to_dict()]
    out = reconcile([], prev, {"twtc"}, _NOW_ISO)
    assert len(out) == 1 and out[0].removedAt is None


# ---------- 前次資料檔的容錯 ----------
# 舊檔是上一個版本的 schema:欄位被改名或新增時,不能讓整支爬蟲中斷(會連新資料都拿不到)。

def _keep_one(prev_entry):
    """只放一筆前次資料,該來源本次成功但沒回傳它 → 會走「沿用舊資料」那條路。"""
    return reconcile([], [prev_entry], set(), _NOW_ISO)


def test_prev_with_unknown_field_is_ignored():
    """舊檔多了後來改名的欄位(如 saleStartTime)→ 忽略該欄位,不要 TypeError 整支掛掉。"""
    p = _twtc("twtc:aaa", "某展", _day(20), _day(25)).to_dict()
    p["saleStartTime"] = "2026-08-08T12:00"          # 已改名的舊欄位
    out = _keep_one(p)
    assert len(out) == 1 and out[0].id == "twtc:aaa"


def test_prev_missing_field_is_dropped_not_fatal():
    """舊檔少了必要欄位 → 丟掉那一筆,其他筆照常保留。"""
    bad = _twtc("twtc:bad", "缺欄位的展", _day(20), _day(25)).to_dict()
    del bad["sourceId"]
    good = _twtc("twtc:good", "正常的展", _day(20), _day(25)).to_dict()
    out = reconcile([], [bad, good], set(), _NOW_ISO)
    assert [e.id for e in out] == ["twtc:good"]


def test_prev_broken_removedAt_does_not_crash():
    """removedAt 不是 ISO → 以前 fromisoformat 會拋 ValueError,現在要能容忍。"""
    p = _twtc("twtc:aaa", "某展", _day(20), _day(25)).to_dict()
    p["removedAt"] = "壞掉的時間字串"
    out = _keep_one(p)
    assert len(out) == 1


def test_prev_broken_removedAt_keeps_record():
    """無法判斷保留期時選擇保留,不要因為解析失敗就默默刪掉使用者的追蹤對象。"""
    p = _twtc("twtc:aaa", "某展", _day(20), _day(25)).to_dict()
    p["removedAt"] = "not-a-date"
    assert len(_keep_one(p)) == 1


def test_prev_not_a_dict_is_skipped():
    """整筆不是物件(例如舊檔被手改成字串)→ 跳過,不影響其他筆。"""
    good = _twtc("twtc:good", "正常的展", _day(20), _day(25)).to_dict()
    out = reconcile([], ["壞掉的一筆", None, good], set(), _NOW_ISO)
    assert [e.id for e in out] == ["twtc:good"]


def test_prev_entry_without_id_is_skipped():
    p = _twtc("twtc:aaa", "某展", _day(20), _day(25)).to_dict()
    p.pop("id")
    good = _twtc("twtc:good", "正常的展", _day(20), _day(25)).to_dict()
    out = reconcile([], [p, good], set(), _NOW_ISO)
    assert [e.id for e in out] == ["twtc:good"]


def test_real_repo_prev_file_still_reconciles():
    """真的 repo 資料檔(上一個 schema)必須能被還原,這是防回歸的重點。"""
    import json as _json
    from pathlib import Path as _Path
    raw = _Path(__file__).resolve().parents[2] / "data" / "exhibitions.json"
    if not raw.exists():
        pytest.skip("沒有 data/exhibitions.json")
    doc = _json.loads(raw.read_text(encoding="utf-8"))
    entries = doc.get("exhibitions", [])
    assert entries, "資料檔應該是空的?"
    # 每一筆都要能還原。不拿「今天」比保留比例:資料一停更,那種斷言就會在某天無聲變紅,
    # 而這個測試跑在爬蟲之前,正好擋住那次本來會修好資料的執行。
    broken = [p.get("id") for p in entries if _exhibition_from_prev(p) is None]
    assert broken == [], f"無法還原:{broken[:5]}"
    reconcile([], entries, set(), _NOW_ISO)   # 整份走一次對帳不能炸


# ---------- 身分延續:moc 跨年續檔 ----------
# 續檔規則跟日曆綁在一起(12/31 → 次年 1/1),所以用「今年」組日期;都在今年或以後,不會被保留期濾掉。
_Y = _TODAY.year


def _moc(id_, title, start, end, venue="奇美博物館", **kw):
    return Exhibition(id=id_, source="moc", sourceId=id_.split(":")[1], title=title,
                      startDate=start, endDate=end, venueName=venue, **kw)


def test_moc_continuation_both_in_source_merged_into_old_id():
    """新舊兩年的登錄同時在來源上 → 併成一筆:id 用舊的,展期接起來,資料用新的。"""
    old = _moc("moc:a1", "大英博物館鉅獻《埃及之王:法老》", f"{_Y}-01-29", f"{_Y}-12-31")
    new = _moc("moc:a2", "大英博物館鉅獻《埃及之王:法老》", f"{_Y + 1}-01-01", f"{_Y + 1}-01-10",
               priceText="新票價")
    prev = [old.to_dict(), new.to_dict()]          # 前次兩筆分開存在
    fresh = [_moc("moc:a1", old.title, old.startDate, old.endDate), new]
    out = reconcile(fresh, prev, {"moc"}, _NOW_ISO)
    assert [e.id for e in out] == ["moc:a1"]       # 新 UID 不再單獨出現(也不留「已下架」殘影)
    e = out[0]
    assert (e.startDate, e.endDate) == (f"{_Y}-01-29", f"{_Y + 1}-01-10")
    assert e.sourceId == "a2" and e.priceText == "新票價"
    assert e.endDateProvisional is False           # 真正的閉展日接上了,不再是 12/31 佔位


def test_moc_continuation_survives_old_record_disappearing():
    """舊登錄閉展被來源濾掉、只剩新登錄 → 仍接回舊 id;之後每天都靠 sourceId 接回。"""
    old = _moc("moc:a1", "三昧堂精工布袋戲展", f"{_Y}-01-31", f"{_Y}-12-31", venue="嘉義縣表演藝術中心")
    new = _moc("moc:a2", "三昧堂精工布袋戲展", f"{_Y + 1}-01-01", f"{_Y + 1}-01-31",
               venue="嘉義縣表演藝術中心")
    day1 = reconcile([new], [old.to_dict()], {"moc"}, _NOW_ISO)
    assert [e.id for e in day1] == ["moc:a1"]
    assert (day1[0].startDate, day1[0].endDate) == (f"{_Y}-01-31", f"{_Y + 1}-01-31")
    again = _moc("moc:a2", new.title, new.startDate, new.endDate, venue=new.venueName)
    day2 = reconcile([again], [e.to_dict() for e in day1], {"moc"}, _NOW_ISO)
    assert [e.id for e in day2] == ["moc:a1"] and day2[0].startDate == f"{_Y}-01-31"


def test_moc_alias_and_old_record_back_in_source_same_day():
    """前次已合併;今天舊、新登錄又同時出現 → 仍是一筆,不會因為兩筆都對到舊 id 而撞號。"""
    merged = _moc("moc:a1", "郵玩數世界", f"{_Y}-06-27", f"{_Y + 1}-01-10")
    merged.sourceId = "a2"
    fresh = [_moc("moc:a1", "郵玩數世界", f"{_Y}-06-27", f"{_Y}-12-31"),
             _moc("moc:a2", "郵玩數世界", f"{_Y + 1}-01-01", f"{_Y + 1}-01-10")]
    out = reconcile(fresh, [merged.to_dict()], {"moc"}, _NOW_ISO)
    assert [(e.id, e.startDate, e.endDate) for e in out] == [
        ("moc:a1", f"{_Y}-06-27", f"{_Y + 1}-01-10")]


def test_moc_not_continuation_when_not_year_boundary():
    """同名同館但不是「12/31 → 次年 1/1~1/7」的銜接 → 兩檔各自獨立,不合併。"""
    a = _moc("moc:b1", "週末市集", _day(10), _day(11))
    b = _moc("moc:b2", "週末市集", _day(17), _day(18))
    out = reconcile([a, b], [], {"moc"}, _NOW_ISO)
    assert sorted(e.id for e in out) == ["moc:b1", "moc:b2"]
    # 跨年但間隔超過 7 天,或場館不同,都不合併
    c = _moc("moc:c1", "年度特展", f"{_Y}-01-01", f"{_Y}-12-31")
    d = _moc("moc:c2", "年度特展", f"{_Y + 1}-01-15", f"{_Y + 1}-12-31")
    e = _moc("moc:c3", "年度特展", f"{_Y + 1}-01-01", f"{_Y + 1}-12-31", venue="別的館")
    out = reconcile([c, d, e], [], {"moc"}, _NOW_ISO)
    assert sorted(x.id for x in out) == ["moc:c1", "moc:c2", "moc:c3"]


def test_end_date_provisional():
    out = {e.id: e for e in reconcile([
        _moc("moc:p1", "館藏精選", f"{_Y}-01-01", f"{_Y}-12-31"),     # 年度登錄
        _moc("moc:p2", "高雄風情油畫展", f"{_Y}-01-02", f"{_Y}-12-31"),  # 1/2 起也是年度登錄
        _moc("moc:p3", "常設展:臺灣的故事", _day(-100), _day(200)),     # 常設展
        _moc("moc:p4", "期間限定特展", _day(-10), _day(20)),            # 真的閉展日
        _twtc("twtc:p5", "某商展", f"{_Y}-12-28", f"{_Y}-12-31"),     # 只有 moc 的 12/31 是佔位
    ], [], {"moc", "twtc"}, _NOW_ISO)}
    assert out["moc:p1"].endDateProvisional and out["moc:p2"].endDateProvisional
    assert out["moc:p3"].endDateProvisional
    assert not out["moc:p4"].endDateProvisional and not out["twtc:p5"].endDateProvisional
    assert "endDateProvisional" in out["moc:p1"].to_dict()     # app 讀得到這個欄位


# ---------- 身分延續:twtc 站內 id、ff 改網址 ----------

def test_twtc_site_id_migration_keeps_legacy_id():
    """改用站內 id 後的第一次執行:用舊公式算出雜湊對回舊 id;之後改名也靠 sourceId 接回。"""
    title, start, end = "2026台北國際旅展", _day(30), _day(33)
    legacy = f"twtc:{twtc_legacy_id(title, start)}"
    prev = [_twtc(legacy, title, start, end).to_dict()]
    fresh = [_twtc("twtc:31047", title, start, end)]
    day1 = reconcile(fresh, prev, {"twtc"}, _NOW_ISO)
    assert [(e.id, e.sourceId) for e in day1] == [(legacy, "31047")]
    # 隔天主辦方改名(相似度很低,舊的啟發式接不回來)→ 靠站內 id 接回
    renamed = [_twtc("twtc:31047", "ITF Taipei", start, end)]
    day2 = reconcile(renamed, [e.to_dict() for e in day1], {"twtc"}, _NOW_ISO)
    assert [(e.id, e.title) for e in day2] == [(legacy, "ITF Taipei")]


def test_twtc_similarity_ignores_ended_candidates():
    """上一屆(已閉展)的同名展不能被當成「改名」接到新的一屆上。"""
    prev = [_twtc("twtc:old", "第36屆台北國際家具展", _day(-20), _day(-17)).to_dict()]
    fresh = [_twtc("twtc:999", "第37屆台北國際家具展", _day(10), _day(13))]
    out = reconcile(fresh, prev, {"twtc"}, _NOW_ISO)
    assert sorted(e.id for e in out) == ["twtc:999", "twtc:old"]


def test_ff_url_change_keeps_old_id():
    """ff 的 id 是詳情頁網址雜湊;網址改了但同名、檔期重疊 → 沿用舊 id。"""
    def ff(id_, title, s, e):
        return Exhibition(id=id_, source="ff", sourceId=id_.split(":")[1], title=title,
                          startDate=s, endDate=e)
    prev = [ff("ff:old", "Fancy Frontier開拓動漫祭 48", _day(60), _day(62)).to_dict()]
    fresh = [ff("ff:new", "Fancy Frontier開拓動漫祭 48", _day(60), _day(62))]
    out = reconcile(fresh, prev, {"ff"}, _NOW_ISO)
    assert [(e.id, e.sourceId) for e in out] == [("ff:old", "new")]
    # 下一屆(檔期不重疊)不能被接到這一屆的 id 上
    nxt = [ff("ff:n49", "Fancy Frontier開拓動漫祭 49", _day(240), _day(242))]
    out = reconcile(nxt, [e.to_dict() for e in out], {"ff"}, _NOW_ISO)
    assert sorted(e.id for e in out) == ["ff:n49", "ff:old"]


# ---------- 保留期 / 下架判定 ----------

def test_fresh_items_ended_long_ago_dropped():
    """來源殘留的舊檔期(本次抓到但閉展超過保留期)也要移出,不能因為「本次有抓到」就永久保留。"""
    fresh = [_twtc("twtc:1", "早就結束的展", _day(-60), _day(-45)),
             _twtc("twtc:2", "剛結束的展", _day(-12), _day(-10)),
             _twtc("twtc:3", "還沒開始的展", _day(5), _day(8))]
    out = reconcile(fresh, [], {"twtc"}, _NOW_ISO)
    assert sorted(e.id for e in out) == ["twtc:2", "twtc:3"]


def test_removed_only_after_two_consecutive_misses():
    """來源時有時無:上一次還在、這次沒抓到 → 先不標下架;連續兩次沒抓到才標。"""
    prev_gen = f"{_day(-1)}T08:00:00+08:00"
    seen_last_run = _twtc("twtc:1", "某展", _day(20), _day(25))
    seen_last_run.lastSeenAt = prev_gen
    missed_before = _twtc("twtc:2", "另一展", _day(20), _day(25))
    missed_before.lastSeenAt = f"{_day(-2)}T08:00:00+08:00"
    out = {e.id: e for e in reconcile(
        [], [seen_last_run.to_dict(), missed_before.to_dict()], {"twtc"}, _NOW_ISO, prev_gen)}
    assert out["twtc:1"].removedAt is None
    assert out["twtc:2"].removedAt == _NOW_ISO


# ---------- links ----------

def test_links_cross_source_only():
    a = _twtc("twtc:aaa", "台北寵物展", _day(20), _day(24))
    b = Exhibition(id="udn:x", source="udn", sourceId="x", title="臺北寵物展",
                   startDate=_day(20), endDate=_day(24))
    c = _twtc("twtc:ccc", "台北寵物展(二館)", _day(20), _day(24))
    links = build_links([a, b, c])
    pairs = {(l.idA, l.idB) for l in links}
    assert ("twtc:aaa", "udn:x") in pairs
    assert ("twtc:aaa", "twtc:ccc") not in pairs  # 同源不建議


def test_links_skip_ended_and_removed():
    """已閉展或已下架的展不建議連結(避免已結束的追蹤展冒出新連結而誤發「開賣了」)。"""
    a = _twtc("twtc:aaa", "台北寵物展", _day(-10), _day(-5))     # 已閉展
    b = Exhibition(id="udn:x", source="udn", sourceId="x", title="台北寵物展",
                   startDate=_day(-12), endDate=_day(3))
    assert build_links([a, b]) == []
    c = _twtc("twtc:ccc", "台北寵物展", _day(1), _day(4))
    c.removedAt = _NOW_ISO                                         # 已下架
    assert build_links([c, b]) == []
    d = _twtc("twtc:ddd", "台北寵物展", _day(1), _day(4))
    assert [(l.idA, l.idB) for l in build_links([d, b])] == [("twtc:ddd", "udn:x")]


def test_links_no_date_overlap_no_link():
    a = _twtc("twtc:aaa", "台北寵物展", _day(20), _day(24))
    b = Exhibition(id="udn:x", source="udn", sourceId="x", title="台北寵物展",
                   startDate=_day(200), endDate=_day(204))
    assert build_links([a, b]) == []
