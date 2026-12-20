#!/usr/bin/env python3
"""
Find entries which describe the same anime but were not merged, and create merge locks for the clear cases.

Why this exists
---------------
The automatic merging only looks at titles and a matching probability, so a new anime often ends up as
two or more entries. livechart.me, anidb.net and simkl.com link to the same anime on other metadata
providers, which the merging never uses. This script combines those links with the data of the entries.

A match is only accepted automatically if ALL of this is true:
  * a page of one entry links to the other entry,
  * no page of either entry links to a different anime on a metadata provider the other one already has,
  * they share a title, and at least one of the two uses it as its main title,
  * type, year of premiere and number of episodes do not contradict each other, and for finished anime the
    linked pages themselves have the same number of episodes,
  * the main titles do not contain different numbers (season, part or movie number),
  * they have no metadata provider in common, and neither has the same metadata provider twice,
  * nobody reviewed them as separate anime (two merge locks, or an isolated entry), and the match was not
    undone before.
Everything else with at least some evidence is only listed for a manual review.

Files in the download control state directory
--------------------------------------------
  merge.lock                 gets the new merge locks. Backed up before every change.
  auto-merge-journal.json    what has been added by which run, and what has been undone. Needed for undo.
  auto-merge-links.json      links found so far. A weekly run only downloads a part of all pages and deletes
                             the pages of the previous week, so the links have to be kept.

New merge locks only show up in the dataset after a reprocess. scripts/run-auto-merge.sh does both steps.

Usage
-----
  ./auto-merge-locks.py                      # preview, changes nothing
  ./auto-merge-locks.py --report FILE        # preview, and write every match with its evidence to FILE
  ./auto-merge-locks.py --apply              # add the accepted matches to merge.lock
  ./auto-merge-locks.py --list               # show previous runs
  ./auto-merge-locks.py --undo last          # undo the latest run (or --undo <run id>, or --undo all)
  ./auto-merge-locks.py --undo-source URL    # undo only the match which contains this URL

A match which has been undone is remembered and never accepted again. --forget-undone removes that memory.

This script contains NO secrets and NO host-specific values; all paths come from config.toml or flags.
"""

import argparse
import collections
import concurrent.futures
import datetime
import fcntl
import itertools
import json
import os
import pathlib
import re
import shutil
import sys
import tomllib
import unicodedata
from urllib.parse import urlparse

MERGE_LOCK = "merge.lock"
JOURNAL = "auto-merge-journal.json"
LINK_STORE = "auto-merge-links.json"
ISOLATED = "checked-isolated-entries.txt"
DATASET = "anime-offline-database-minified.json"
WORKERS = min(8, os.cpu_count() or 1)

# animecountdown.com is derived from simkl.com when the dataset is built. It is not a crawled source.
EXCLUDED_HOSTS = {"animecountdown.com"}

# Metadata providers whose pages link to the same anime on other metadata providers.
LINKING_HOSTS = ("livechart.me", "anidb.net", "simkl.com")

LINK_PATTERNS = {
    "anidb.net": (r"anidb\.net/(?:anime/|a)(\d+)", "https://anidb.net/anime/"),
    "anilist.co": (r"anilist\.co/anime/(\d+)", "https://anilist.co/anime/"),
    "anime-planet.com": (r"anime-planet\.com/anime/([a-z0-9-]+)", "https://anime-planet.com/anime/"),
    "animenewsnetwork.com": (r"animenewsnetwork\.com/encyclopedia/anime\.php\?id=(\d+)",
                             "https://animenewsnetwork.com/encyclopedia/anime.php?id="),
    "anisearch.com": (r"anisearch\.(?:com|de)/anime/(\d+)", "https://anisearch.com/anime/"),
    "kitsu.app": (r"kitsu\.(?:io|app)/anime/(\d+)", "https://kitsu.app/anime/"),
    "livechart.me": (r"livechart\.me/anime/(\d+)", "https://livechart.me/anime/"),
    "myanimelist.net": (r"myanimelist\.net/anime/(\d+)", "https://myanimelist.net/anime/"),
}
LINK_PATTERNS = {host: (re.compile(r'href="https?://(?:www\.)?' + pattern), prefix)
                 for host, (pattern, prefix) in LINK_PATTERNS.items()}

ROMAN = {"ii": 2, "iii": 3, "iv": 4, "v": 5, "vi": 6, "vii": 7, "viii": 8, "ix": 9}
ORDINAL_WORDS = {"second": 2, "third": 3, "fourth": 4, "fifth": 5, "sixth": 6, "final": -1}
# A shorter title is too generic to be evidence.
MIN_TITLE_LENGTH = 4


def host_of(source):
    return urlparse(source).hostname


def normalize_title(title):
    title = unicodedata.normalize("NFKC", title).lower()
    return re.sub(r"[\W_]+", "", title)


def title_numbers(title):
    """Numbers which tell seasons, parts and movies apart. A year in brackets is not one of them."""
    title = unicodedata.normalize("NFKC", title).lower()
    title = re.sub(r"\((?:19|20)\d\d\)", " ", title)
    numbers = {int(number) for number in re.findall(r"\d+", title)}
    words = re.findall(r"[^\W\d_]+", title)
    numbers.update(ROMAN[word] for word in words if word in ROMAN)
    numbers.update(ORDINAL_WORDS[word] for word in words if word in ORDINAL_WORDS)
    return numbers


def links_of_page(task):
    source, path = task
    content = pathlib.Path(path).read_text(encoding="utf-8", errors="replace")
    own_host = host_of(source)
    result = []
    for host, (pattern, prefix) in LINK_PATTERNS.items():
        if host == own_host:
            continue
        found = set(pattern.findall(content))
        # More than one link to the same metadata provider does not tell which one is meant.
        if len(found) == 1:
            result.append(prefix + found.pop())
    return source, sorted(result)


def read_dcs_file(path):
    anime = json.loads(pathlib.Path(path).read_text(encoding="utf-8"))["_anime"]
    return anime["sources"][0], {
        "title": anime["title"],
        "titles": sorted({normalize_title(t) for t in [anime["title"], *anime.get("synonyms", [])]}),
        "type": anime["type"],
        "episodes": anime["episodes"],
        "status": anime["status"],
        "year": anime["animeSeason"].get("year") or 0,
    }


def load_dcs(dcs_dir):
    files = [str(f) for d in sorted(dcs_dir.iterdir()) if d.is_dir() for f in sorted(d.glob("*.dcs"))]
    with concurrent.futures.ProcessPoolExecutor(WORKERS) as pool:
        return dict(pool.map(read_dcs_file, files, chunksize=500))


def load_links(dcs_dir, downloads_dir, known_sources):
    """Stored links, updated with all pages which are currently on disk."""
    store = dcs_dir / LINK_STORE
    links = json.loads(store.read_text(encoding="utf-8")) if store.is_file() else {}
    tasks = {}
    weeks = sorted(d for d in downloads_dir.iterdir() if re.fullmatch(r"\d{4}-\d{2}", d.name)) if downloads_dir.is_dir() else []
    for week in weeks:
        for host in LINKING_HOSTS:
            for page in (week / host).glob("*.html"):
                source = f"https://{host}/anime/{page.stem}"
                if source in known_sources:
                    tasks[source] = str(page)
    with concurrent.futures.ProcessPoolExecutor(WORKERS) as pool:
        links.update(pool.map(links_of_page, sorted(tasks.items()), chunksize=100))
    return {source: targets for source, targets in links.items() if source in known_sources}, len(tasks)


def load_dataset(dataset_file):
    data = json.loads(dataset_file.read_text(encoding="utf-8"))["data"]
    return [sorted(s for s in entry["sources"] if host_of(s) not in EXCLUDED_HOSTS) for entry in data]


def load_merge_locks(dcs_dir):
    path = dcs_dir / MERGE_LOCK
    return json.loads(path.read_text(encoding="utf-8"))["mergeLocks"] if path.is_file() else []


def load_isolated(dcs_dir):
    path = dcs_dir / ISOLATED
    return {line.strip() for line in path.read_text(encoding="utf-8").splitlines() if line.strip()} if path.is_file() else set()


def load_journal(dcs_dir):
    path = dcs_dir / JOURNAL
    return json.loads(path.read_text(encoding="utf-8")) if path.is_file() else {"runs": [], "undone": []}


def write_atomically(path, text):
    temporary = path.with_name(path.name + ".tmp")
    temporary.write_text(text, encoding="utf-8")
    os.replace(temporary, path)


def save_merge_locks(dcs_dir, locks):
    """Same format as DefaultMergeLockAccessor writes it. Refuses to write a file the app would reject."""
    duplicates = [s for s, n in collections.Counter(s for lock in locks for s in lock).items() if n > 1]
    if duplicates:
        sys.exit(f"error: refusing to write {MERGE_LOCK}, sources in more than one merge lock: {duplicates[:5]}")
    path = dcs_dir / MERGE_LOCK
    if path.is_file():
        stamp = datetime.datetime.now().strftime("%Y%m%d-%H%M%S-%f")
        shutil.copy2(path, dcs_dir / f"{MERGE_LOCK}.bak-{stamp}")
    write_atomically(path, json.dumps({"mergeLocks": locks}, indent=2, ensure_ascii=False))


class Matcher:
    """Rates pairs of entries. Entries are lists of sources."""

    def __init__(self, entries, anime, links, locks=(), isolated=frozenset(), undone=()):
        self.entries = entries
        self.anime = anime
        self.links = links
        self.owner = {source: index for index, entry in enumerate(entries) for source in entry}
        self.lock_of = {source: index for index, lock in enumerate(locks) for source in lock}
        self.isolated = isolated
        # For every undone match the entries it consisted of. None of them may be matched with each other again.
        self.undone = collections.defaultdict(set)
        for number, match in enumerate(undone):
            for position, entry in enumerate(match["entries"]):
                for source in entry:
                    self.undone[source].add((number, position))
        self.hosts = [{host_of(source) for source in entry} for entry in entries]

    def titles(self, index):
        return {t for s in self.entries[index] for t in self.anime[s]["titles"] if len(t) >= MIN_TITLE_LENGTH}

    def main_titles(self, index):
        return {normalize_title(self.anime[s]["title"]) for s in self.entries[index]}

    def values(self, index, key, unknown):
        return {self.anime[s][key] for s in self.entries[index]} - {unknown}

    def linked_pairs(self):
        pairs = collections.defaultdict(set)
        for source, targets in self.links.items():
            a = self.owner.get(source)
            if a is None:
                continue
            for target in targets:
                b = self.owner.get(target)
                if b is not None and a != b:
                    pairs[frozenset((a, b))].add((source, target))
        return pairs

    def contradicting_links(self, a, b):
        """Links of one entry to a different anime on a metadata provider which the other entry already has."""
        result = []
        for x, y in ((a, b), (b, a)):
            for source in self.entries[x]:
                for target in self.links.get(source, []):
                    if target not in self.entries[y] and host_of(target) in self.hosts[y]:
                        result.append((source, target))
        return result

    def objections(self, a, b):
        """Reasons against merging two linked entries without a manual review."""
        result = []
        if self.hosts[a] & self.hosts[b]:
            result.append("metadata provider in common")
        # Probably merged incorrectly already. A merge lock would make that permanent.
        if any(len(self.hosts[i]) < len(self.entries[i]) for i in (a, b)):
            result.append("metadata provider twice in one entry")
        if self.contradicting_links(a, b):
            result.append("link to a different anime")
        shared = self.titles(a) & self.titles(b)
        if not shared:
            result.append("no common title")
        elif not shared & (self.main_titles(a) | self.main_titles(b)):
            result.append("common title is only a synonym")
        types_a, types_b = self.values(a, "type", "UNKNOWN"), self.values(b, "type", "UNKNOWN")
        if types_a and types_b and not types_a & types_b:
            result.append("different type")
        years_a, years_b = self.values(a, "year", 0), self.values(b, "year", 0)
        if years_a and years_b and not years_a & years_b:
            result.append("different year")
        # An anime which has not finished often has a placeholder instead of the real number of episodes.
        finished = all("FINISHED" in self.values(i, "status", "UNKNOWN") for i in (a, b))
        episodes_a, episodes_b = self.values(a, "episodes", 0), self.values(b, "episodes", 0)
        if finished and episodes_a and episodes_b and not episodes_a & episodes_b:
            result.append("different number of episodes")
        elif self.linked_pages_disagree(a, b):
            result.append("linked pages disagree on number of episodes")
        if self.different_numbers(a, b):
            result.append("different numbers in title")
        locks = [{self.lock_of[s] for s in self.entries[i] if s in self.lock_of} for i in (a, b)]
        if locks[0] and locks[1] and locks[0] != locks[1]:
            result.append("reviewed as separate anime")
        if any(s in self.isolated and s not in self.lock_of for i in (a, b) for s in self.entries[i]):
            result.append("reviewed as isolated entry")
        undone_a, undone_b = ({u for s in self.entries[i] for u in self.undone.get(s, ())} for i in (a, b))
        if any(x[0] == y[0] and x[1] != y[1] for x in undone_a for y in undone_b):
            result.append("undone before")
        return result

    def linked_pages_disagree(self, a, b):
        """
        True if finished anime are linked, but no linked pair of pages has the same number of episodes. Finds a
        whole series which is linked to one of its parts, which the values of all sources together can hide.
        """
        episodes = []
        for x, y in ((a, b), (b, a)):
            for source in self.entries[x]:
                for target in self.links.get(source, []):
                    if target in self.entries[y]:
                        pair = self.anime[source], self.anime[target]
                        if all(p["status"] == "FINISHED" and p["episodes"] for p in pair):
                            episodes.append(pair[0]["episodes"] == pair[1]["episodes"])
        return bool(episodes) and not any(episodes)

    def different_numbers(self, a, b):
        """True unless some main title of the one has the same numbers as some main title of the other."""
        numbers = [{frozenset(title_numbers(self.anime[s]["title"])) for s in self.entries[i]} for i in (a, b)]
        return not numbers[0] & numbers[1]

    def evaluate(self):
        """Returns (accepted groups, pairs which need a review)."""
        pairs = self.linked_pairs()
        review, strong = [], {}
        for pair, evidence in pairs.items():
            a, b = sorted(pair)
            reasons = self.objections(a, b)
            if reasons:
                review.append({"entries": [a, b], "links": sorted(evidence), "reasons": reasons})
            else:
                strong[pair] = evidence

        accepted = []
        for group in connected(strong):
            evidence = sorted(link for pair, links in strong.items() if pair <= set(group) for link in links)
            # Every entry of a bigger group has to fit to every other one, not only to its neighbour.
            reasons = sorted({r for a, b in itertools.combinations(group, 2) for r in self.objections(a, b)})
            match = {"entries": group, "links": evidence, "reasons": reasons}
            (review if reasons else accepted).append(match)
        return accepted, review


def connected(pairs):
    parent = {}

    def find(x):
        parent.setdefault(x, x)
        while parent[x] != x:
            parent[x] = parent[parent[x]]
            x = parent[x]
        return x

    for pair in pairs:
        a, b = pair
        parent[find(a)] = find(b)
    groups = collections.defaultdict(list)
    for x in list(parent):
        groups[find(x)].append(x)
    return sorted(sorted(group) for group in groups.values())


def describe(matcher, match):
    lines = []
    for index in match["entries"]:
        def show(key, unknown):
            return "/".join(str(v) for v in sorted(matcher.values(index, key, unknown))) or "?"
        titles = sorted({matcher.anime[s]["title"] for s in matcher.entries[index]})
        lines.append(f"  - {' | '.join(titles)}")
        lines.append(f"    type {show('type', 'UNKNOWN')}, year {show('year', 0)}, episodes {show('episodes', 0)}, status {show('status', 'UNKNOWN')}")
        lines.extend(f"    {source}" for source in matcher.entries[index])
    lines.extend(f"  link: {source} -> {target}" for source, target in match["links"])
    if match["reasons"]:
        lines.append(f"  needs review: {', '.join(match['reasons'])}")
    return "\n".join(lines)


def report_text(matcher, accepted, review):
    parts = [f"ACCEPTED MATCHES: {len(accepted)}\n"]
    parts.extend(f"[A{n}]\n{describe(matcher, m)}\n" for n, m in enumerate(accepted, 1))
    parts.append(f"\nMATCHES WHICH NEED A REVIEW: {len(review)}\n")
    parts.extend(f"[R{n}]\n{describe(matcher, m)}\n" for n, m in enumerate(review, 1))
    return "\n".join(parts)


def apply_matches(dcs_dir, matcher, accepted, locks, journal):
    """Adds the accepted matches to the merge locks and records how to undo them."""
    lock_of = {source: lock for lock in locks for source in lock}
    matches = []
    for match in accepted:
        # The entry with a merge lock, otherwise the biggest one, is what the others are added to.
        target = max(match["entries"], key=lambda i: (any(s in lock_of for s in matcher.entries[i]), len(matcher.entries[i])))
        into = matcher.entries[target]
        added = sorted(s for i in match["entries"] if i != target for s in matcher.entries[i])
        existing = next((lock_of[s] for s in into if s in lock_of), None)
        new = sorted({*into, *added} - set(existing or []))
        if existing is None:
            locks.append(new)
        else:
            existing.extend(new)
            existing.sort()
        matches.append({
            "title": matcher.anime[into[0]]["title"],
            "entries": [matcher.entries[i] for i in match["entries"]],
            "into": into,
            "added": added,
            # Everything this run added to merge.lock. Undo removes exactly these sources again.
            "lockedByThisRun": new,
            "links": match["links"],
        })
    run_id = datetime.datetime.now().strftime("%Y%m%d-%H%M%S")
    journal["runs"].append({"id": run_id, "matches": matches})
    # The journal goes first. If the second write fails, undo finds nothing to remove, which is harmless.
    write_atomically(dcs_dir / JOURNAL, json.dumps(journal, indent=2, ensure_ascii=False))
    save_merge_locks(dcs_dir, locks)
    return run_id


def undo_matches(dcs_dir, locks, journal, selected):
    """Removes the sources which the selected matches added to merge.lock, and nothing else."""
    remove = {s for match in selected for s in match["lockedByThisRun"]}
    result = [[s for s in lock if s not in remove] for lock in locks]
    journal["undone"].extend(selected)
    for run in journal["runs"]:
        run["matches"] = [m for m in run["matches"] if not any(m is s for s in selected)]
    journal["runs"] = [run for run in journal["runs"] if run["matches"]]
    save_merge_locks(dcs_dir, [lock for lock in result if lock])
    write_atomically(dcs_dir / JOURNAL, json.dumps(journal, indent=2, ensure_ascii=False))


def resolve_paths(args):
    config = {}
    if not (args.dcs_dir and args.output_dir and args.downloads_dir):
        run_dir = pathlib.Path(os.environ.get("MODB_RUN_DIR", pathlib.Path.home() / "modb-run"))
        config_file = run_dir / "config.toml"
        if not config_file.is_file():
            sys.exit(f"error: no config.toml in {run_dir} (set MODB_RUN_DIR or pass all directories)")
        config = tomllib.loads(config_file.read_text(encoding="utf-8"))["modb"]["app"]
    return (pathlib.Path(args.dcs_dir or config["downloadControlStateDirectory"]),
            pathlib.Path(args.output_dir or config["outputDirectory"]),
            pathlib.Path(args.downloads_dir or config["downloadsDirectory"]))


def main():
    parser = argparse.ArgumentParser(description="Create merge locks for entries which were missed by the automatic merging.")
    action = parser.add_mutually_exclusive_group()
    action.add_argument("--apply", action="store_true", help="add the accepted matches to merge.lock (default: preview)")
    action.add_argument("--list", action="store_true", help="show previous runs")
    action.add_argument("--undo", metavar="RUN", help="undo a run: 'last', 'all' or a run id from --list")
    action.add_argument("--undo-source", metavar="URL", help="undo only the match which contains this URL")
    action.add_argument("--forget-undone", action="store_true", help="allow undone matches to be accepted again")
    parser.add_argument("--report", metavar="FILE", help="write all matches including their evidence, or what has been undone, to FILE")
    parser.add_argument("--dcs-dir", help="default: downloadControlStateDirectory from config.toml")
    parser.add_argument("--output-dir", help="default: outputDirectory from config.toml")
    parser.add_argument("--downloads-dir", help="default: downloadsDirectory from config.toml")
    args = parser.parse_args()
    dcs_dir, output_dir, downloads_dir = resolve_paths(args)

    # Keeps two runs from changing merge.lock at the same time. Opened read-only, so a preview writes nothing.
    directory = os.open(dcs_dir, os.O_RDONLY)
    try:
        fcntl.flock(directory, fcntl.LOCK_EX | fcntl.LOCK_NB)
    except OSError:
        sys.exit("error: another auto-merge-locks.py is already running")

    journal = load_journal(dcs_dir)

    if args.list:
        for run in journal["runs"]:
            print(f"{run['id']}: {len(run['matches'])} matches")
            for match in run["matches"]:
                print(f"  {match['title']}: {', '.join(match['added'])}")
        print(f"undone matches: {len(journal['undone'])}")
        return 0

    if args.forget_undone:
        print(f"forgot {len(journal['undone'])} undone matches")
        journal["undone"] = []
        write_atomically(dcs_dir / JOURNAL, json.dumps(journal, indent=2, ensure_ascii=False))
        return 0

    if args.undo or args.undo_source:
        runs = journal["runs"]
        if args.undo_source:
            selected = [m for r in runs for m in r["matches"] if args.undo_source in (*m["added"], *m["into"])]
        elif args.undo == "all":
            selected = [m for r in runs for m in r["matches"]]
        else:
            wanted = runs[-1]["id"] if args.undo == "last" and runs else args.undo
            selected = [m for r in runs if r["id"] == wanted for m in r["matches"]]
        if not selected:
            sys.exit("error: nothing found to undo (see --list)")
        undo_matches(dcs_dir, load_merge_locks(dcs_dir), journal, selected)
        if args.report:
            lines = [f"UNDONE MATCHES: {len(selected)}"]
            lines.extend(f"  - {m['title']}\n    removed from {MERGE_LOCK}: {', '.join(m['lockedByThisRun'])}" for m in selected)
            pathlib.Path(args.report).write_text("\n".join(lines) + "\n", encoding="utf-8")
        print(f"undid {len(selected)} matches. The dataset has to be reprocessed (run-auto-merge.sh does that itself).")
        return 0

    anime = load_dcs(dcs_dir)
    entries = load_dataset(output_dir / DATASET)
    missing = [s for entry in entries for s in entry if s not in anime]
    if missing:
        sys.exit(f"error: the dataset has {len(missing)} sources without a dcs file, for example {missing[0]}")
    links, pages = load_links(dcs_dir, downloads_dir, anime.keys())
    locks = load_merge_locks(dcs_dir)
    matcher = Matcher(entries, anime, links, locks, load_isolated(dcs_dir), journal["undone"])
    accepted, review = matcher.evaluate()

    print(f"entries: {len(entries)}, pages read: {pages}, pages with known links: {len(links)}")
    print(f"accepted matches: {len(accepted)}, entries which disappear: {sum(len(m['entries']) - 1 for m in accepted)}")
    print(f"matches which need a review: {len(review)}")
    if args.report:
        pathlib.Path(args.report).write_text(report_text(matcher, accepted, review), encoding="utf-8")
        print("all matches have been written to the report")

    if not args.apply:
        print("preview only, nothing has been changed (use --apply)")
        return 0

    write_atomically(dcs_dir / LINK_STORE, json.dumps(links, separators=(",", ":"), sort_keys=True))
    if accepted:
        run_id = apply_matches(dcs_dir, matcher, accepted, locks, journal)
        print(f"added to {MERGE_LOCK} as run {run_id}. Undo with --undo {run_id}")
    else:
        print(f"nothing to add to {MERGE_LOCK}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
