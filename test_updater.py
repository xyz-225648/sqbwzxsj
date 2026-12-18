# -*- coding: utf-8 -*-
"""updater.py 的替换/等待逻辑单测（不需要打包 exe）。"""
import os
import subprocess
import sys
import tempfile
import time
import unittest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import updater


def _read(p):
    with open(p, 'rb') as f:
        return f.read()


class TestReplaceWithBackup(unittest.TestCase):
    def setUp(self):
        self.d = tempfile.mkdtemp(prefix='sqzy_upd_test_')
        self.target = os.path.join(self.d, 'app.exe')
        self.src = os.path.join(self.d, 'new.exe')
        with open(self.target, 'wb') as f:
            f.write(b'OLD')
        with open(self.src, 'wb') as f:
            f.write(b'NEW')

    def tearDown(self):
        for n in ('app.exe', 'app.exe.old', 'app.exe.new', 'new.exe'):
            try:
                os.remove(os.path.join(self.d, n))
            except Exception:
                pass
        try:
            os.rmdir(self.d)
        except Exception:
            pass

    def test_success_moves_old_and_places_new(self):
        ok, why = updater.replace_with_backup(self.src, self.target)
        self.assertTrue(ok)
        self.assertEqual(_read(self.target), b'NEW')
        self.assertEqual(_read(self.target + '.old'), b'OLD')

    def test_failure_rolls_back_to_old(self):
        os.remove(self.src)   # 源没了：os.replace + copyfile 都失败 → 回滚
        ok, why = updater.replace_with_backup(self.src, self.target)
        self.assertFalse(ok)
        self.assertEqual(why, 'place')
        self.assertEqual(open(self.target, 'rb').read(), b'OLD')
        self.assertFalse(os.path.exists(self.target + '.old'))

    def test_busy_when_rename_fails(self):
        real = os.replace

        def boom(a, b):
            raise OSError('locked')

        os.replace = boom
        try:
            ok, why = updater.replace_with_backup(self.src, self.target, tries=1)
        finally:
            os.replace = real
        self.assertFalse(ok)
        self.assertEqual(why, 'busy')
        self.assertEqual(open(self.target, 'rb').read(), b'OLD')


class TestWaitPids(unittest.TestCase):
    def test_short_process_exits_before_timeout(self):
        p = subprocess.Popen([sys.executable, '-c', 'import time; time.sleep(0.6)'])
        t0 = time.time()
        updater.wait_pids_exit([p.pid], timeout_s=10)
        dt = time.time() - t0
        self.assertLess(dt, 5.0)
        self.assertIsNotNone(p.wait(timeout=5))

    def test_still_alive_gets_killed_after_timeout(self):
        p = subprocess.Popen([sys.executable, '-c', 'import time; time.sleep(60)'])
        try:
            updater.wait_pids_exit([p.pid], timeout_s=1.0)
            time.sleep(0.5)
            self.assertIsNotNone(p.poll())
        finally:
            try:
                p.kill()
            except Exception:
                pass


if __name__ == '__main__':
    unittest.main(verbosity=2)