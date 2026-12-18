# -*- coding: utf-8 -*-
"""make_program_txt.py 单元测试：本地没有安装包时「沿用已有 program.txt」还是「拒绝发布」。

python test_make_program_txt.py
"""
import io
import json
import os
import shutil
import sys
import tempfile
import unittest

try:
    sys.stdout.reconfigure(encoding='utf-8', errors='replace')
except Exception:
    pass

import make_program_txt as mpt

APP_PY = "SHELL_VERSION = 'v9.9.9'\n"
MANIFEST = ('<manifest xmlns:android="http://schemas.android.com/apk/res/android" '
            'package="com.sqzytc.timetable" android:versionName="9.9.9" />')


def good_info():
    return {
        'exe': 'v9.9.9', 'apk': 'v9.9.9', 'tag': 'v9.9.9', 't': '2026-01-01 00:00',
        'apkRepoPath': 'apk/sqzy-timetable-v9.9.9.apk',
        'exeUrl': 'https://gitee.com/xyz-225648/sqbwzxsj/releases/download/v9.9.9/x.exe',
        'apkUrl': 'https://gitee.com/xyz-225648/sqbwzxsj/releases/download/v9.9.9/x.apk',
        'exeSha256': 'a' * 64, 'exeSize': 27793792,
        'apkSha256': 'b' * 64, 'apkSize': 148328,
        'apkMirror': ['https://cdn.jsdelivr.net/gh/xyz-225648/sqbwzxsj@v9.9.9/apk/sqzy-timetable-v9.9.9.apk'],
    }


def program_text(info):
    return 'window.SQZY_PROGRAM=' + json.dumps(info, ensure_ascii=False) + ';' + chr(10)


class TestMakeProgramTxt(unittest.TestCase):
    def setUp(self):
        self.root = tempfile.mkdtemp(prefix='sqzy_mpt_')
        self.old_root = mpt.ROOT
        self.old_fetch = mpt.fetch_remote_program
        mpt.ROOT = self.root
        mpt.fetch_remote_program = lambda: None
        os.makedirs(os.path.join(self.root, '.apkbuild', 'app'))
        self._write('app.py', APP_PY)
        self._write(os.path.join('.apkbuild', 'app', 'AndroidManifest.xml'), MANIFEST)

    def tearDown(self):
        mpt.ROOT = self.old_root
        mpt.fetch_remote_program = self.old_fetch
        shutil.rmtree(self.root, ignore_errors=True)

    def _write(self, name, content):
        p = os.path.join(self.root, name)
        os.makedirs(os.path.dirname(p), exist_ok=True)
        with io.open(p, 'w', encoding='utf-8', newline=chr(10)) as f:
            f.write(content)
        return p

    def test_missing_artifacts_reuse_existing_when_shell_version_unchanged(self):
        info = good_info()
        self._write('program.txt', program_text(info))
        got = mpt.build('x.html', 'v2.4.19', '2026-01-02 00:00')
        self.assertEqual(got, info)   # 原样沿用：t / sha / size 都不变

    def test_missing_artifacts_remote_fallback(self):
        info = good_info()
        mpt.fetch_remote_program = lambda: program_text(info)
        got = mpt.build('x.html', 'v2.4.19', '2026-01-02 00:00')
        self.assertEqual(got, info)

    def test_missing_artifacts_fail_when_no_existing(self):
        with self.assertRaises(SystemExit):
            mpt.build('x.html', 'v2.4.19', '2026-01-02 00:00')

    def test_missing_artifacts_fail_when_existing_version_mismatch(self):
        info = good_info()
        info['exe'] = info['apk'] = info['tag'] = 'v9.9.8'
        self._write('program.txt', program_text(info))
        with self.assertRaises(SystemExit):
            mpt.build('x.html', 'v2.4.19', '2026-01-02 00:00')

    def test_missing_artifacts_fail_when_existing_degraded(self):
        info = good_info()
        info['apkSha256'] = None
        info['apkSize'] = None
        self._write('program.txt', program_text(info))
        with self.assertRaises(SystemExit):
            mpt.build('x.html', 'v2.4.19', '2026-01-02 00:00')

    def test_both_artifacts_present_compute_fresh(self):
        self._write('宿迁职业技术学院作息时间表.exe', 'E' * 2048)
        self._write('宿迁职业技术学院作息时间表.apk', 'A' * 1024)
        old = good_info()
        old['exeSha256'] = 'c' * 64
        self._write('program.txt', program_text(old))   # 旧清单不该被沿用
        got = mpt.build('x.html', 'v2.4.19', '2026-01-02 00:00')
        self.assertEqual(got['exeSize'], 2048)
        self.assertEqual(got['apkSize'], 1024)
        self.assertNotEqual(got['exeSha256'], 'c' * 64)
        self.assertEqual(got['tag'], 'v9.9.9')

    def test_one_artifact_missing_reuses_existing(self):
        info = good_info()
        self._write('program.txt', program_text(info))
        self._write('宿迁职业技术学院作息时间表.apk', 'A' * 1024)
        got = mpt.build('x.html', 'v2.4.19', '2026-01-02 00:00')
        self.assertEqual(got, info)


if __name__ == '__main__':
    unittest.main(verbosity=2)
