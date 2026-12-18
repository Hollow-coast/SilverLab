"""Conservative main-only sync. Never merge, force-push or publish manual commits."""
import argparse
import fcntl
import os
from pathlib import Path
import subprocess
import sys
import time

def git(*args):
    return subprocess.check_output(["git", "--literal-pathspecs", *args])

def line(*args):
    return os.fsdecode(git(*args)).strip()

def log(message):
    print(message)
    with (state/"autocommit.log").open("a") as out:
        print(time.strftime("[%Y-%m-%d %H:%M:%S]"), message, file=out)

def candidates():
    entries = git("status","--porcelain=v1","-z","--no-renames","--untracked-files=all").split(b"\0")
    paths = []
    for entry in filter(None,entries):
        p = Path(os.fsdecode(entry[3:]))
        if entry[:2] not in (b"??", b" M", b" D"):
            log("SKIP: staged, conflicted or special paths require manual review")
            return []
        if p.parts[0] in (".workbuddy-ai","_devlog") or p.name == "SilverLab-macOS-Apple-Silicon-full-report.md":
            continue
        if p.name.lower().startswith(".env") or p.name.lower() in ("local.properties","keystore.properties") or p.suffix.lower() in (
                ".jks",".keystore",".key",".p12",".pem",".apk",".ipa",".dng",".slneg"):
            log("SKIP: private file or generated artifact")
            return []
        if p.is_symlink() or (p.exists() and (not p.is_file() or p.stat().st_size>20*1024**2)):
            log("SKIP: symlink, nested repository or large file")
            return []
        paths.append(str(p))
    return paths

def run():
    if any((state/f).exists() for f in ("autocommit.pause","index.lock","MERGE_HEAD","REBASE_HEAD",
            "CHERRY_PICK_HEAD","REVERT_HEAD","BISECT_LOG","rebase-merge","rebase-apply","sequencer")):
        return
    if line("rev-parse","--abbrev-ref","HEAD") != "main":
        return
    pending = state/"autocommit.pending"
    paths = candidates()
    if args.dry_run:
        print("DRY-RUN:",len(paths),"eligible paths",repr(paths[:8]))
        return
    if not paths and not pending.exists():
        return
    if paths and not args.now:
        # For a removed directory, walk to its nearest surviving ancestor.
        def modified(p):
            path = Path(p)
            while not path.exists():
                path = path.parent
            return path.stat().st_mtime
        newest = max(map(modified,paths))
        if time.time()-newest < int(os.getenv("AUTOCOMMIT_QUIET","45")):
            return
    head = line("rev-parse","HEAD")
    remote = line("ls-remote","--exit-code","origin","refs/heads/main").split()[0]
    if pending.exists() and pending.read_text().strip()==remote:
        pending.unlink()
    if remote != head:
        # Retry exactly one commit made here, only on top of its original remote parent.
        if pending.exists() and pending.read_text().strip()==head and line("rev-parse","HEAD^")==remote:
            push(head,pending)
        else:
            log("SKIP: local and remote main differ. Sync manually before new commits.")
        return
    if not paths or pending.exists() or paths!=candidates() or line("rev-parse","HEAD")!=head:
        return
    if (state/"autocommit.pause").exists() or line("rev-parse","--abbrev-ref","HEAD")!="main":
        return
    git("add","-A","--",*paths)
    staged = set(filter(None,git("diff","--cached","--name-only","--no-renames","-z").split(b"\0")))
    if not staged or staged != set(map(os.fsencode,paths)):
        log("SKIP: index changed. Review staging manually.")
        return
    git("diff","--cached","--check")
    areas = sorted({Path(p).parts[0] for p in paths})
    title = args.message or "Update " + ", ".join(areas[:3]) + " — " + ", ".join(Path(p).name for p in paths[:3])
    # Commit the validated index snapshot. Reject a concurrent edit instead of
    # re-reading working files via git commit --only (which can include later changes).
    tree = line("write-tree")
    if line("rev-parse","HEAD")!=head or (state/"autocommit.pause").exists():
        return
    git("commit","-q","-m",title.splitlines()[0][:100],"-m","\n".join(paths))
    if line("rev-parse","HEAD^{tree}") != tree:
        raise RuntimeError("Index changed during commit. Review locally before pushing.")
    commit = line("rev-parse","HEAD")
    if line("rev-parse","HEAD^")!=remote:
        raise RuntimeError("HEAD moved, manual review required")
    pending.write_text(commit)
    push(commit,pending)

def push(commit,pending):
    git("-c","http.lowSpeedLimit=1000","-c","http.lowSpeedTime=30","push","-q","origin",commit+":refs/heads/main")
    pending.unlink()
    log("Pushed "+commit[:12])

if __name__=="__main__":
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--dry-run",action="store_true")
    parser.add_argument("--now",action="store_true")
    parser.add_argument("-m","--message")
    args=parser.parse_args()
    os.chdir(os.getenv("SILVERLAB_REPO",Path(__file__).resolve().parents[1]))
    state=Path(line("rev-parse","--absolute-git-dir"))
    with (state/"autocommit.flock").open("a") as lock:
        try:
            fcntl.flock(lock,fcntl.LOCK_EX|fcntl.LOCK_NB)
        except BlockingIOError:
            sys.exit(0)
        (state/"autocommit.heartbeat").write_text(str(int(time.time()))+"\n")
        try:
            run()
        except (OSError,ValueError,RuntimeError,subprocess.CalledProcessError) as error:
            log("ERROR: "+str(error))
            sys.exit(1)
