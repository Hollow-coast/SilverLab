"""Regression tests. All remotes are private temporary repositories."""
import os
from pathlib import Path
import subprocess
import tempfile
import unittest

SCRIPT = Path(__file__).with_name("autocommit.sh").resolve()

class SyncTest(unittest.TestCase):
    def git(self,*args):
        return subprocess.check_output(["git",*args],cwd=self.repo,text=True).strip()

    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.repo = Path(tmp.name)
        self.git("init","-q","-b","main")
        self.git("config","user.email","test@example.org")
        self.git("config","user.name","QA")
        self.git("config","commit.gpgsign","false")
        self.git("init","--bare","-q",".git/remote")
        self.git("remote","add","origin",str(self.repo/".git/remote"))
        (self.repo/"base").write_text("1")
        self.git("add","base")
        self.git("commit","-qm","base")
        self.git("push","-q","origin","main")
        self.start=self.git("rev-parse","HEAD")

    def sync(self,*flags,success=True):
        result=subprocess.run(["zsh",SCRIPT,"--now",*flags],cwd=self.repo,
            env=dict(os.environ,SILVERLAB_REPO=str(self.repo)),capture_output=True,text=True)
        self.assertEqual(result.returncode==0,success,result.stderr)

    def test_exact_paths_and_memory(self):
        (self.repo/".workbuddy-ai").mkdir()
        (self.repo/".workbuddy-ai/memory.md").touch()
        (self.repo/"base").unlink()
        (self.repo/"name with space").write_text("2")
        self.sync("--dry-run")
        self.assertEqual(self.git("rev-parse","HEAD"), self.start)
        self.sync("-m","Test changes")
        self.assertEqual(self.git("ls-tree","--name-only","HEAD"),"name with space")
        self.assertEqual(self.git("log","-1","--format=%s"),"Test changes")
        self.assertEqual(self.git("rev-parse","HEAD"),self.git("rev-parse","origin/main"))

    def test_do_not_push_manual_or_staged_changes(self):
        (self.repo/"base").write_text("2")
        self.git("add","base")
        self.sync()
        self.assertEqual(self.git("diff","--cached","--name-only"),"base")
        self.git("commit","-qm","manual")
        (self.repo/"next").touch()
        self.sync()
        self.assertEqual(self.git("rev-parse","origin/main"),self.start)
        self.assertEqual(self.git("log","-1","--format=%s"),"manual")

    def test_remote_moved(self):
        self.git("commit","--allow-empty","-qm","remote")
        self.git("push","-q","origin","main")
        self.git("reset","--soft",self.start)
        (self.repo/"next").touch()
        self.sync()
        self.assertEqual(self.git("rev-parse","HEAD"),self.start)

    def test_retry_without_piling_up_commits(self):
        hook=self.repo/".git/remote/hooks/pre-receive"
        hook.write_text("#!/bin/sh\nexit 1\n")
        hook.chmod(0o755)
        (self.repo/"next").touch()
        self.sync(success=False)
        pending=self.git("rev-parse","HEAD")
        self.assertNotEqual(pending,self.start)
        (self.repo/"later").touch()
        self.sync(success=False)
        self.assertEqual(self.git("rev-parse","HEAD"),pending)
        hook.unlink()
        self.sync()
        self.assertEqual(self.git("rev-parse","origin/main"),pending)
        self.assertEqual(self.git("status","--short"),"?? later")

    def test_skip_secret(self):
        (self.repo/"base").write_text("2")
        (self.repo/"nested").mkdir()
        (self.repo/"nested/.env.production").touch()
        self.sync()
        self.assertEqual(self.git("rev-parse","HEAD"),self.start)

if __name__=="__main__":
    unittest.main()
