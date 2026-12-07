"""GitHub-Actions auf unveränderliche Commit-SHA fixiert (SE8).

Sicherheitsregel: Jede ``uses:``-Zeile in den Workflows muss an einen
vollen 40-Zeichen-Commit gebunden sein — Versions-Tags (@v6) sind
verschiebbar und erlauben einem Angreifer, Code in den CI-Lauf zu
schleusen. Der Test schlägt fehl, solange noch eine Action an eine
Versionsnummer statt an eine SHA gebunden ist.
"""

import re
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
WORKFLOWS = [
    REPO / ".github" / "workflows" / "build.yml",
    REPO / ".github" / "workflows" / "python.yml",
]
# Nach der Kennung darf ein Kommentar folgen (zum Beispiel „# v6“).
USES_RE = re.compile(r"^\s*-?\s*(?:uses:)?\s*([\w.-]+(?:/[\w.-]+)*)@([^\s#]+)\s*(?:#.*)?$")

FULL_SHA_RE = re.compile(r"^[0-9a-f]{40}$")


def test_alle_workflows_existieren():
    fehlt = [str(p) for p in WORKFLOWS if not p.exists()]
    assert fehlt == [], f"Workflows fehlen: {fehlt}"


def test_jede_uses_zeile_ist_commit_sha():
    """Jede Action muss @<40-Zeichen-Hex-Commit> tragen, nicht @vX."""
    verstoesse = []
    for wf in WORKFLOWS:
        erkannt = 0
        for i, zeile in enumerate(wf.read_text(encoding="utf-8").splitlines(), start=1):
            m = USES_RE.search(zeile)
            if not m:
                continue
            erkannt += 1
            action, kennung = m.groups()
            if not FULL_SHA_RE.match(kennung):
                verstoesse.append(f"{wf.name}:{i} {action}@{kennung}")
        # Selbstprüfung: Erkennt das Muster keine Zeile, wäre der Test wirkungslos.
        assert erkannt > 0, f"{wf.name}: keine uses-Zeile erkannt"
    assert verstoesse == [], (
        "Action(s) nicht an Commit-SHA gebunden, sondern an bewegliches Tag: "
        + ", ".join(verstoesse)
    )
