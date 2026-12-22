#!/usr/bin/env python3
"""Counts the versions of the program and prints the tables of README.md. Standard library only.

  measure.py                    print the tables; needs the class files that `./gradlew :compare:test` leaves
  measure.py write              put them into README.md
  measure.py check              exit with 1 if README.md has other tables, or if a sentence that rests on them is wrong
  measure.py generate DIR N     write a version with N generated feature modules for each side into DIR

A code line is a line that is left after comments, blank lines, imports and the package line are removed.
A reference is a class, or a member of a class, that the compiled code of another module names: one of this program, or one
of the platform or the library. It is counted once per module that names it. A module is a feature (`bank.limit`) or a
package (`bank.limit.adapter`).
"""
import difflib, pathlib, re, struct, sys

HERE = pathlib.Path(__file__).resolve().parent
SIDES = ["clean", "lean", "ballarch"]
FEATURES = ["base", "F1 daily limit", "F2 points", "F3 freeze", "F4 mail", "F5 statement", "F6 fee"]
TOKEN = re.compile(r'"(?:\\.|[^"\\])*"|\w+|[^\w\s]+')
CODE = re.compile(r'("(?:\\.|[^"\\\n])*")|/\*.*?\*/|//[^\n]*', re.S)


def code(text):
    """The code lines of a Kotlin file."""
    lines = CODE.sub(lambda m: m[1] or "", text).split("\n")
    return [l.strip() for l in lines if l.strip() and not re.match(r"\s*(import|package)\b", l)]


def files(*folders):
    """Path to text; a file in a later folder replaces the one of an earlier folder."""
    return {str(p.relative_to(f)): p.read_text() for f in folders for p in sorted(f.rglob("*.kt"))}


def version(side, n):
    return files(*sorted(p for p in (HERE / side).iterdir() if p.is_dir())[: n + 1])


def lines(tree): return sum(len(code(t)) for t in tree.values())
def tokens(tree): return sum(len(TOKEN.findall(l)) for t in tree.values() for l in code(t))


def change(old, new):
    """What it takes to get from one version to the next: new files, edited files, lines in new files, lines added to and
    removed from existing files. A changed line is one removed and one added."""
    created = [p for p in new if p not in old]
    edited, added, removed = 0, 0, 0
    for p in old:
        diff = [d[0] for d in difflib.ndiff(code(old[p]), code(new[p]))]
        plus, minus = diff.count("+"), diff.count("-")
        edited += bool(plus + minus); added += plus; removed += minus
    return len(created), edited, sum(len(code(new[p])) for p in created), added, removed


# ---- references, from the constant pools of the class files

def named(data):
    """The class that a class file defines, and every (class, member) that it names."""
    at, pool, count = 10, {}, struct.unpack_from(">H", data, 8)[0]
    i = 1
    while i < count:
        tag = data[at]
        if tag == 1:
            size = struct.unpack_from(">H", data, at + 1)[0]
            pool[i] = data[at + 3 : at + 3 + size].decode("utf8", "replace"); at += 3 + size
        else:
            size = {3: 4, 4: 4, 5: 8, 6: 8, 15: 3}.get(tag, 2 if tag in (7, 8, 16, 19, 20) else 4)
            pool[i] = (tag, *struct.unpack_from(">HH" if size == 4 else ">H", data, at + 1)); at += 1 + size
        i += 2 if tag in (5, 6) else 1
    name = lambda c: pool[pool[c][1]]
    tagged = lambda *tags: [(i, e) for i, e in pool.items() if not isinstance(e, str) and e[0] in tags]
    uses = {(name(i), "") for i, _ in tagged(7)} | {(name(e[1]), pool[pool[e[2]][1]]) for _, e in tagged(9, 10, 11)}
    return name(struct.unpack_from(">H", data, at + 2)[0]), uses


NO_RULES = re.compile(r"/adapter/|/storage/|Adapter|Kt\b")   # a class that ends in Kt holds functions: Main, or the web part

def references(folder, module, outside=False, rules=False):
    """The references from one module to another or, if [outside], to the platform and the library; with [rules], only those
    of the business rules."""
    found, paths = set(), [*(HERE / "build/classes/kotlin" / folder).rglob("*.class")]
    if not paths: sys.exit(f"no class files for {folder}: run ./gradlew :compare:test first")
    for path in paths:
        own, uses = named(path.read_bytes())
        if rules and NO_RULES.search(own): continue
        found |= {(module(own), c, m) for c, m in uses
                  if (c.startswith(("platform/", "ballarch/")) if outside else c.startswith("bank/") and module(c) != module(own))}
    return len(found)


def feature(name): return name.split("/")[1] if name.count("/") > 1 else "main"
def package(name): return name.rsplit("/", 1)[0]


# ---- generated modules

STEM = re.compile(r"[lL]imit|[sS]pent|[pP]oints")

def generated(side, n):
    """The program with the hooks of F1 and F2 and n modules: copies of F1 and F2 in turn, and their lines in Main."""
    copy = lambda text, i: STEM.sub(lambda m: m[0] + str(i), text)
    kinds = [re.compile(r"[lL]imit|[sS]pent"), re.compile(r"[pP]oints")]
    tree = {}
    for path, text in version(side, 2).items():
        kind = next((k for k in (0, 1) if re.match(r"bank/(limit|points)/", path) and kinds[k].search(path)), None)
        if kind is not None:
            for i in range(kind + 1, n + 1, 2): tree[copy(path, i)] = copy(text, i)
        elif path == "bank/Main.kt":
            out = []
            for l in text.split("\n"):
                kind = next((k for k in (0, 1) if kinds[k].search(l)), None)
                out += [l] if kind is None else [copy(l, i) for i in range(kind + 1, n + 1, 2)]
            tree[path] = "\n".join(out)
        else: tree[path] = text
    return tree


# ---- tables

def table(head, rows):
    return ["| " + " | ".join(map(str, r)) + " |" for r in [head, ["---"] + ["---:"] * (len(head) - 1), *rows]]


def layers():
    """Where the lines of the first version are, and the totals of the first and the last version."""
    parts = [("domain and services, or module", r"domain/|application/(?!Ports)|Accounts"), ("output ports", "Ports|storage/Storage"),
             ("persistence", "Persistence|DbStorage"), ("web", "Controller|Web"), ("composition root", "Main")]
    rows = []
    for s in SIDES + ["script"]:
        first, script = version(s, 0), s == "script"
        rows.append([s, *["" if script else lines({p: t for p, t in first.items() if re.search(pattern, p)}) for _, pattern in parts],
                     lines(first), tokens(first),
                     *(["", ""] if script else [lines(version(s, 6)), tokens(version(s, 6))])])
    head = ["first version", *[name for name, _ in parts], "all lines", "tokens", "lines with F1 to F6", "tokens with F1 to F6"]
    return table(head, rows)


def coupling():
    rows = [("between packages, first version", 0, {}), ("between packages, with F1 to F6", 6, {}),
            ("to the platform or the library, first version", 0, {"outside": True}), ("the same, with F1 to F6", 6, {"outside": True}),
            ("of these, in the business rules", 6, {"outside": True, "rules": True})]
    return table(["references", *SIDES], [[name, *[references(f"{s}-{n}", package, **which) for s in SIDES]] for name, n, which in rows])


def growth():
    rows, sums = [], {s: [0] * 6 for s in SIDES}
    for n in range(1, 7):
        row = [FEATURES[n]]
        for s in SIDES:
            c = [*change(version(s, n - 1), version(s, n)), references(f"{s}-{n}", feature) - references(f"{s}-{n - 1}", feature)]
            sums[s] = [a + b for a, b in zip(sums[s], c)]
            row += cells(c)
        rows.append(row)
    rows.append(["all six"] + [x for s in SIDES for x in cells(sums[s])])
    return table(["step"] + [f"{s}: {x}" for s in SIDES for x in ("lines", "files", "refs")], rows)


def cells(c):
    created, edited, fresh, added, removed, refs = c
    return [f"{fresh} + {added} − {removed}", f"{created} + {edited}", refs]


LIBRARY, PLATFORM = lines(files(HERE.parent / "src/main/kotlin")), lines(files(HERE / "platform"))
EVEN = ["break-even, platform free", "break-even, platform counted"]

def net(side):
    """The lines that each of F1 to F5 adds to the program, less those that it removes. The hooks of F1 are there before."""
    pairs = [(generated(side, 0), generated(side, 1)), *[(version(side, n - 1), version(side, n)) for n in range(2, 6)]]
    return [lines(new) - lines(old) for old, new in pairs]


def mean(side): return sum(net(side)) / 5
def slope(side, size=lines): return (size(generated(side, 32)) - size(generated(side, 2))) / 30


def even(side, per_module, free=0):
    """The number of modules after which Ballarch with its library has fewer lines, or None. [free] lines do not count."""
    gain = per_module(side) - per_module("ballarch")
    return (LIBRARY - free + lines(generated("ballarch", 0)) - lines(generated(side, 0))) / gain if gain > 0 else None


def evens(side, per_module):
    found = [even(side, per_module), even(side, per_module, PLATFORM)]
    return ["", ""] if side == "ballarch" else [f"{n:.0f} modules" if n else "never" for n in found]


def modules():
    return table(["net lines", *FEATURES[1:6], "mean", *EVEN], [[s, *net(s), f"{mean(s):.1f}", *evens(s, mean)] for s in SIDES])


def totals():
    rows = []
    for s in SIDES:
        steps = [change(generated(s, n), generated(s, n + 1)) for n in range(32)]
        rows.append([s, *[lines(generated(s, n)) for n in (1, 8, 32)], f"{slope(s):.1f}", f"{slope(s, tokens):.0f}",
                     max(c[1] for c in steps), sum(c[4] for c in steps), *evens(s, slope)])
    head = ["generated modules", "lines with 1", "with 8", "with 32", "lines per module", "tokens per module"]
    return table([*head, "files edited per module", "lines removed", *EVEN], rows)


def sentences():
    """The sentences of README.md that rest on the tables, each with whether its words are true."""
    clean, lean, ball = ([size(version(s, n)) for size in (lines, tokens) for n in (0, 6)] for s in SIDES)
    edited = [[change(version(s, n - 1), version(s, n))[1] for n in range(1, 7)] for s in SIDES]
    (hooks, same, one), (x, y, z) = ([["no", "one", "two", "three", "four"][e[n]] for e in edited] for n in (0, 5))
    refs = [[references(f"{s}-6", package, outside) for outside in (False, True)] for s in SIDES]
    more = lambda side: [a > b for a, b in zip(net("ballarch"), net(side))]
    about = lambda per_module: 5 * round(even("clean", per_module) / 5)
    return [
        ("Ballarch needs about two thirds of the code of `clean` and slightly more lines than `lean`",
         all(abs(b / c - 2 / 3) < 0.06 for b, c in zip(ball, clean)) and all(1 < b / l < 1.1 for b, l in zip(ball[:2], lean))),
        (f"Ballarch is smaller than `clean` only from about {about(mean)} modules on ({about(slope)} if all are like F1 and F2), and "
         "never smaller than `lean`", not even("lean", mean) and not even("lean", slope)),
        (f"The first module that extends the transfer edits {hooks} files in `clean` and `lean` and {one} in Ballarch. Each later module "
         f"edits one file in all three. A change of the transfer itself edits {x} files, {y}, and {z}",
         hooks == same and all(e[1:5] == [1] * 4 for e in edited)),
        ("The modules of Ballarch name each other less, and their library more",
         all(refs[2][0] < between and refs[2][1] > outside for between, outside in refs[:2])),
        ("In them Ballarch does better than on average: over F1 to F5 it takes "
         f"{mean('ballarch'):.1f} lines per module, `clean` {mean('clean'):.1f} and `lean` {mean('lean'):.1f}",
         all(slope("ballarch") / slope(s) < mean("ballarch") / mean(s) for s in SIDES[:2])),
        ("`lean` has fewer lines, in the first version, with all features and per module",
         lean[0] < ball[0] and lean[1] < ball[1] and mean("lean") < mean("ballarch") and slope("lean") < slope("ballarch")),
        ("F4 and F5 take more lines than in `clean` and `lean`, and F1 to F3 more than in `lean`",
         more("clean") == [False] * 3 + [True] * 2 and all(more("lean"))),
    ]


def update(readme, blocks):
    """The text of README.md with each table replaced by the one that starts with the same cell."""
    for block in blocks:
        start = re.match(r"\| [^|]+ \||The library has", block)[0]
        readme, found = re.subn(rf"(?m)^{re.escape(start)}[^\n]*(\n\|[^\n]*)*", lambda _: block, readme)
        if found != 1: sys.exit(f"README.md has {found} tables that start with {start}")
    return readme


def main():
    if sys.argv[1:2] == ["generate"]:
        for s in SIDES:
            for path, text in generated(s, int(sys.argv[3])).items():
                target = pathlib.Path(sys.argv[2]) / f"{s}-2-x{sys.argv[3]}" / path
                target.parent.mkdir(parents=True, exist_ok=True)
                target.write_text(text)
        return
    size = f"The library has {LIBRARY} code lines, the platform {PLATFORM}."
    out = [*layers(), "", *coupling(), "", *growth(), "", size, "", *modules(), "", *totals()]
    readme = HERE / "README.md"
    if sys.argv[1:] in (["check"], ["write"]):
        old, new = readme.read_text(), update(readme.read_text(), "\n".join(out).split("\n\n"))
        if sys.argv[1] == "write": readme.write_text(new)
        elif old != new: sys.exit("README.md is out of date; run measure.py write")
        wrong = [s for s, true in sentences() if not true or s not in " ".join(new.split())]
        if wrong: sys.exit("not in README.md, or no longer true:\n" + "\n".join(wrong))
    else: print("\n".join(out))


if __name__ == "__main__":
    main()
