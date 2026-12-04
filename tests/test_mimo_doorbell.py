#!/usr/bin/env python3
"""MiMo doorbell JVM state-machine contracts, SQLite lease alarm, and Android IPC wiring."""

import re
import shutil
import sqlite3
import subprocess
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
SRC = ROOT / 'src/io/github/internetbugs/localainotif'


class MiMoDoorbellTest(unittest.TestCase):
    @unittest.skipUnless(shutil.which('java') and shutil.which('javac'), 'needs JDK 17')
    def test_queue_interleavings(self):
        with tempfile.TemporaryDirectory() as output:
            subprocess.run(['javac', '--release', '17', '-encoding', 'UTF-8', '-d', output,
                            str(SRC / 'MiMoDoorbell.java'),
                            str(ROOT / 'tests/MiMoDoorbellContractTest.java')], check=True)
            subprocess.run(['java', '-Xverify:all', '-cp', output,
                            'io.github.internetbugs.localainotif.MiMoDoorbellContractTest'], check=True)

    def test_sqlite_arms_only_the_earliest_recoverable_lease(self):
        broker = (SRC / 'MiMoBroker.java').read_text('utf-8')
        # Run the actual query supplied to Android's rawQuery, not a Python copy of its conditions.
        self.assertIn('db.rawQuery(NEXT_RETRY_LEASE_SQL,', broker)
        source = re.search(r'NEXT_RETRY_LEASE_SQL\s*=\s*([^;]+);', broker).group(1)
        sql = ''.join(re.findall(r'"([^"]+)"', source))
        db = sqlite3.connect(':memory:')
        self.addCleanup(db.close)
        db.execute('CREATE TABLE requests(state TEXT, lease_until INTEGER, deadline_at INTEGER, attempts INTEGER)')
        now = 1000

        def next_alarm():
            return db.execute(sql, ('running', str(now), '3')).fetchone()[0]

        self.assertIsNone(next_alarm(), 'empty DB scheduled polling')
        db.executemany('INSERT INTO requests VALUES(?,?,?,?)', [
            ('done', 1500, 4000, 1), ('failed', 1500, 4000, 1), ('pending', 0, 4000, 1),
            ('running', 1000, 4000, 1),  # maintain handles an already expired lease now
            ('running', 1500, 1500, 1),  # will hit the hard deadline, not retryable
            ('running', 1500, 4000, 3),  # attempts exhausted
        ])
        self.assertIsNone(next_alarm(), 'terminal/non-retryable rows requested more claims')
        db.executemany('INSERT INTO requests VALUES(?,?,?,?)', [
            ('running', 2700, 4000, 1), ('running', 1700, 4000, 2),
        ])
        self.assertEqual(1700, next_alarm())
        now = 1700
        self.assertEqual(2700, next_alarm())
        now = 2700
        self.assertIsNone(next_alarm())

    def test_restart_requeues_only_the_exact_running_lease(self):
        broker = (SRC / 'MiMoBroker.java').read_text('utf-8')
        stale = broker.split('if (!MiMoProtocol.leaseMatchesRevision(token, revision))', 1)[1].split('return notFound();', 1)[0]
        self.assertIn('if (enabled) hintRequeued(releaseTrusted(extras))', stale)
        release = broker.split('private Bundle releaseTrusted(', 1)[1].split('private void hintRequeued(', 1)[0]
        self.assertIn('maintainLocked(db, now)', release)
        self.assertIn('deadline <= now || attempts >= MAX_ATTEMPTS', release)
        self.assertRegex(release, r'db\.update\(TABLE,\s*values,\s*LEASE_OWNER_SELECTION,')
        owner = re.search(r'LEASE_OWNER_SELECTION = "([^"]+)"', broker).group(1)
        db = sqlite3.connect(':memory:')
        self.addCleanup(db.close)
        db.execute('CREATE TABLE requests(id TEXT PRIMARY KEY, state TEXT, lease_token TEXT, attempts INTEGER)')
        db.execute("INSERT INTO requests VALUES('stable-id','running','old:token',1)")

        def release_old():
            return db.execute("UPDATE requests SET state='pending',lease_token=NULL WHERE " + owner,
                              ('stable-id', 'running', 'old:token')).rowcount

        self.assertEqual(1, release_old(), 'provider restart stranded the stable ID')
        self.assertEqual(('pending', 1), db.execute('SELECT state,attempts FROM requests').fetchone())
        self.assertEqual(0, release_old(), 'duplicate old callback requeued twice')
        db.execute("UPDATE requests SET state='running',lease_token='new:token',attempts=2")
        self.assertEqual(0, release_old(), 'stale completion stole the replacement lease')
        db.execute("UPDATE requests SET state='failed',lease_token='old:token'")
        self.assertEqual(0, release_old(), 'explicit reset was resurrected')

    def test_absent_queue_does_not_get_created_by_claim(self):
        broker = (SRC / 'MiMoBroker.java').read_text('utf-8')
        claim = broker.split('private Bundle claimTrusted(', 1)[1].split('db.beginTransaction()', 1)[0]
        self.assertLess(claim.index('if (!hasQueue()) return notFound()'), claim.index('store.getWritableDatabase()'))
        put = broker.split('private synchronized Bundle insertOrJoin(', 1)[1].split('db.insertWithOnConflict(', 1)[0]
        self.assertLess(put.index('store.getWritableDatabase()'), put.index('queueExists = true'))

    def test_android_wiring(self):
        broker = (SRC / 'MiMoBroker.java').read_text('utf-8')
        worker = (SRC / 'MiMoWorker.java').read_text('utf-8')
        enqueue = broker.split('private synchronized Bundle insertOrJoin', 1)[1].split('private synchronized void hintCommittedWork', 1)[0]
        self.assertLess(enqueue.index('db.insertWithOnConflict('), enqueue.index('hintCommittedWork(deadline)'))
        bell = broker.split('new Intent(MiMoProtocol.ACTION_WORK_AVAILABLE)', 1)[1].split('options.toBundle()', 1)[0]
        self.assertIn('setPackage(MiMoProtocol.AI_SERVICE_PACKAGE)', bell)
        self.assertNotIn('putExtra', bell)
        self.assertIn('setShareIdentityEnabled(true)', broker)
        handle = broker.split('Bundle handleWorkerCall(', 1)[1].split('return claim;', 1)[0]
        self.assertLess(handle.index('enforceAiServiceCaller()'), handle.index('registerTrusted(binder)'))
        self.assertIn('binder.linkToDeath(next, 0)', broker)
        self.assertIn('if (!link.forget(this)) return;', broker)
        self.assertIn('MiMoProtocol.AUTHORITY.equals(getSentFromPackage() + ".provider")', worker)
        work = worker.split('if (MiMoProtocol.ACTION_WORK_AVAILABLE.equals(intent.getAction()))', 1)[1].split('else if', 1)[0]
        self.assertIn('ring();', work)
        self.assertNotIn('enterDrain(', work)
        self.assertIn('retryIn(doorbell.empty(', worker)
        self.assertNotIn('scheduleIdlePoll', worker)


if __name__ == '__main__':
    unittest.main()
