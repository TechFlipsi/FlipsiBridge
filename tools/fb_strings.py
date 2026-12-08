#!/usr/bin/env python3
"""W34 Sprachen: Werkzeug für die Übersetzungsdateien von FlipsiBridge.

Aufrufe (im Ordner tools/; Übersetzungsdateien liegen in tools/<Kürzel>/):
  python3 fb_strings.py quelle                  # Quell-Auszüge aus dem Repo erzeugen (Englisch = Vorlage)
  python3 fb_strings.py pruefe <sprache>        # Übersetzung prüfen (Zählung, Platzhalter, Leere, Länge)
  python3 fb_strings.py bauen <sprache>            # XML-Dateien für values-<sprache> erzeugen

Regeln:
- Quellsprache ist Englisch (app/src/main/res/values = Standard-Fassung).
- Eine neue Sprache: `quelle` ausführen, die TSV-Dateien nach <Kürzel>/uebersetzung-<Name>.tsv übersetzen,
  `pruefe <Kürzel>` bis „fehler“ leer ist, `bauen <Kürzel>`, dann AppLanguage.OPTIONS und labelRes ergänzen.
- Formate: Quelle „key<TAB>text“ je Zeile; die Sonstiges-Datei trägt vorne den Dateinamen
  („onboarding“ oder „wear“). Übersetzungen nutzen dasselbe Format unter <sprache>/uebersetzung-<name>.tsv.
- Platzhalter (%1$s, %2$d, %s …) müssen unverändert bleiben; die Schreibweise der Platzhalter
  wird je Zeile gegen die Quelle geprüft.
- Das Werkzeug escaped beim Schreiben selbst (&&, <, >, Apostroph, Anführungszeichen) — die
  Übersetzung enthält KEINE XML-Kennzeichnung.
"""
import html
import json
import pathlib
import re
import sys
import xml.etree.ElementTree as ET

REPO = pathlib.Path(__file__).resolve().parents[1] / "hermes-android-bridge"
APP_RES = REPO / "app/src/main/res"
WEAR_RES = REPO / "wear/src/main/res"
HIER = pathlib.Path(__file__).resolve().parent
QUELLE = HIER / "quelle"
STRING_RE = re.compile(r'<string\s([^>]*)name="([^"]+)"([^>]*)>(.*?)</string>', re.S)
PLATZ = re.compile(r"%(?:\d+\$)?[sdf.0-9]*[sdf]")
TEILE = 6  # Zahl der Teile für strings.xml
DEKL = '<?xml version="1.0" encoding="utf-8"?>\n'
KOPF_RE = re.compile(r"^<\?xml[^>]*\?>\s*<!--.*?-->\s*", re.S)


def unescape(s: str) -> str:
    # Ein `\n` (zwei Zeichen) bleibt stehen: es markiert einen Absatzumbruch und
    # muss in der Übersetzung unverändert vorkommen.
    s = html.unescape(s)  # &amp; &lt; &gt; &quot; &apos; &#…;
    return s.replace("\\'", "'").replace('\\"', '"')


def escape(s: str) -> str:
    # Backslashes bleiben (erlaubt ist nur `\n` als Absatzumbruch; geprüft in pruefe()).
    s = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
    return s.replace("'", "\\'").replace('"', '\\"')


def eintraege(datei: pathlib.Path):
    """[(name, text)] in Dateireihenfolge; nur übersetzbare Zeilen."""
    roh = datei.read_text(encoding="utf-8")
    if "<![CDATA[" in roh:
        raise SystemExit(f"CDATA in {datei} — vom Werkzeug nicht abgedeckt")
    out = []
    for m in STRING_RE.finditer(roh):
        attrs = m.group(1) + m.group(3)
        if 'translatable="false"' in attrs:
            continue
        out.append((m.group(2), unescape(m.group(4))))
    return out, roh


def quelle():
    for d in (QUELLE,):
        d.mkdir(parents=True, exist_ok=True)
    strg, _ = eintraege(APP_RES / "values/strings.xml")
    n = -(-len(strg) // TEILE)  # aufrunden
    for i in range(TEILE):
        teil = strg[i * n:(i + 1) * n]
        (QUELLE / f"strings-{i + 1}.tsv").write_text(
            "".join(f"{k}\t{t}\n" for k, t in teil), encoding="utf-8"
        )
    sonst = [("onboarding", k, t) for k, t in eintraege(APP_RES / "values/onboarding_multi_server.xml")[0]]
    sonst += [("wear", k, t) for k, t in eintraege(WEAR_RES / "values/strings.xml")[0]]
    (QUELLE / "sonstige-1.tsv").write_text(
        "".join(f"{d}\t{k}\t{t}\n" for d, k, t in sonst), encoding="utf-8"
    )
    print("strings:", len(strg), "Teile:", TEILE, "| sonstige:", len(sonst))
    print("Zeichen gesamt:", sum(len(t) for _, t in strg) + sum(len(t) for _, _, t in sonst))
    # Selbstprüfung: Quelltexte ohne Tabulator/Zeilenumbruch
    bad = [k for k, t in strg if "\t" in t or "\n" in t] + [k for _, k, t in sonst if "\t" in t or "\n" in t]
    print("Zeilen mit Tab/Umbruch (muss leer sein):", bad)
    # Führt ein Text mit @ oder ? ein, braucht er beim Schreiben Anführungszeichen
    print("Mit @ oder ? am Anfang:", [k for k, t in strg if t[:1] in "@?"] + [k for _, k, t in sonst if t[:1] in "@?"])


def lese_tsv(p: pathlib.Path):
    out = []
    for nr, line in enumerate(p.read_text(encoding="utf-8").splitlines(), 1):
        if not line.strip():
            continue
        parts = line.split("\t")
        out.append((nr, parts))
    return out


def platzhalter(text: str):
    return sorted(PLATZ.findall(text))


def lade_sprache(lang: str):
    """{(datei, key): (text, zeile)} aus <lang>/uebersetzung-*.tsv"""
    res = {}
    doppelt = []
    for p in sorted((HIER / lang).glob("uebersetzung-*.tsv")):
        for nr, parts in lese_tsv(p):
            if len(parts) not in (2, 3):
                raise SystemExit(f"{p.name}:{nr}: Zeile hat {len(parts)} Spalten statt 2 oder 3")
            if len(parts) == 2:
                d, k, t = "strings", parts[0], parts[1]
            else:
                d, k, t = parts[0], parts[1], parts[2]
            if (d, k) in res:
                doppelt.append((p.name, nr, d, k))
            res[(d, k)] = (t, f"{p.name}:{nr}")
    return res, doppelt


def quell_map():
    q = {}
    for p in sorted(QUELLE.glob("strings-*.tsv")):
        for nr, parts in lese_tsv(p):
            q[("strings", parts[0])] = (parts[1] if len(parts) > 1 else "", f"{p.name}:{nr}")
    for nr, parts in lese_tsv(QUELLE / "sonstige-1.tsv"):
        q[(parts[0], parts[1])] = (parts[2] if len(parts) > 2 else "", f"sonstige-1.tsv:{nr}")
    return q


def pruefe(lang: str):
    q = quell_map()
    res, doppelt = lade_sprache(lang)
    fehler, hinweise = [], []
    for doppel in doppelt:
        fehler.append(("doppelt", doppel))
    for schl, (qt, qzeile) in q.items():
        if schl not in res:
            fehler.append(("fehlt", schl, qzeile))
            continue
        tt, tzeile = res[schl]
        if qt.strip() == "":
            continue
        if tt.strip() == "":
            fehler.append(("leer", schl, tzeile))
            continue
        if tt == "PLACEHOLDER_TEXT":
            fehler.append(("platzhalter", schl, tzeile))
        # Führende oder abschließende Leerraumzeichen gehören zum Text (er wird
        # oft mit einem weiteren Text zusammengesetzt) — wie in der Quelle.
        if (qt != qt.strip()) != (tt != tt.strip()):
            fehler.append(("rand", schl, tzeile, "Quellende: %r" % qt[-6:]))
        if "\t" in tt or "\n" in tt:
            fehler.append(("tab_umbruch", schl, tzeile))
        if re.search(r"\\(?!n)", tt) or tt.endswith("\\"):
            fehler.append(("backslash", schl, tzeile))
        # Absatzumbrüche (`\n`) müssen erhalten bleiben
        if qt.count("\\n") > tt.count("\\n"):
            fehler.append(("absatz", schl, tzeile, qt.count("\\n"), tt.count("\\n")))
        if platzhalter(qt) != platzhalter(tt):
            fehler.append(("platzhalter", schl, tzeile, platzhalter(qt), platzhalter(tt)))
        if tt.strip() != qt.strip():
            continue
        # identisch mit Quelle: nur Hinweis (kann richtig sein, z. B. Eigennamen)
        if len(qt.split()) >= 3:
            hinweise.append(("identisch", schl, tzeile))
    ueber = [s for s in res if s not in q]
    if ueber:
        fehler.append(("zuviel", ueber[:10]))
    # Länge: sehr kurz oder sehr lang gegenüber der Quelle (Hinweis)
    for schl, (tt, tzeile) in res.items():
        if schl in q and len(q[schl][0]) >= 25:
            r = len(tt) / len(q[schl][0])
            if r < 0.45 or r > 2.2:
                hinweise.append(("laenge", schl, tzeile, round(r, 2)))
    print(json.dumps({
        "sprache": lang, "quelle": len(q), "uebersetzt": len([s for s in res if s in q]),
        "fehler": fehler, "hinweise": hinweise,
    }, ensure_ascii=False, indent=1))
    return 0 if not fehler else 1


def bauen(lang: str):
    """Schreibt values-<lang>/ für App und Uhr in der Reihenfolge der Standard-Fassung."""
    q = quell_map()
    res, _ = lade_sprache(lang)
    for schl in q:
        if schl not in res:
            raise SystemExit("Übersetzung fehlt: %s/%s (%s)" % (schl[0], schl[1], q[schl][1]))

    def text_for(datei):
        return {k[1]: res[k][0] for k in res if k[0] == datei}

    kopf = (
        "<!-- Sprachfassung %s: übersetzt auf Grundlage der englischen Standard-Fassung (values/).\n"
        "     Namen und Reihenfolge folgen ihr; Änderungen an Texten zuerst dort vornehmen.\n-->\n" % lang
    )

    def vorlage(p: pathlib.Path) -> str:
        t = p.read_text(encoding="utf-8")
        # Kopf der Standard-Fassung (Deklaration + erster Kommentar) durch den Sprachkopf ersetzen
        if KOPF_RE.match(t):
            return DEKL + kopf + KOPF_RE.sub("", t, count=1)
        return DEKL + kopf + t

    def schreibe(ziel: pathlib.Path, vorl: str, text: dict) -> int:
        def repl(m):
            attrs = m.group(1) + m.group(3)
            name = m.group(2)
            if 'translatable="false"' in attrs:
                # Nur in der Standard-Fassung; eine Sprachfassung führt sie nicht
                return ""
            if name not in text:
                raise SystemExit("%s: %s hat keine Übersetzung" % (ziel.name, name))
            w = escape(text[name])
            if w[:1] in "@?":
                # Android wertet ein führendes @ oder ? als Verweis — deshalb in Anführungen setzen
                w = '\\"' + w + '\\"'
            g1 = m.group(1)
            if g1 and not g1.endswith(" "):
                g1 += " "
            return '<string %sname="%s"%s>%s</string>' % (g1, name, m.group(3), w)

        ziel.parent.mkdir(parents=True, exist_ok=True)
        ziel.write_text(STRING_RE.sub(repl, vorl), encoding="utf-8")
        ET.parse(ziel)
        return len(text)

    ziele = (
        (APP_RES / ("values-%s/strings.xml" % lang), vorlage(APP_RES / "values/strings.xml"), text_for("strings")),
        (APP_RES / ("values-%s/onboarding_multi_server.xml" % lang), vorlage(APP_RES / "values/onboarding_multi_server.xml"), text_for("onboarding")),
        (WEAR_RES / ("values-%s/strings.xml" % lang), vorlage(WEAR_RES / "values/strings.xml"), text_for("wear")),
    )
    n = [schreibe(z, v, t) for z, v, t in ziele]
    print("%s: geschrieben strings=%d onboarding=%d wear=%d" % (lang, n[0], n[1], n[2]))


if __name__ == "__main__":
    befehl = sys.argv[1] if len(sys.argv) > 1 else ""
    if befehl == "quelle":
        quelle()
    elif befehl == "pruefe":
        sys.exit(pruefe(sys.argv[2]))
    elif befehl == "bauen":
        bauen(sys.argv[2])
    else:
        print(__doc__)
