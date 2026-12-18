# -*- coding: utf-8 -*-
"""notices.txt 格式校验（发布闸门用）：python check_notices.py

规则与页面 parseNotices 保持一致：
- # 开头是整行注释，行尾 # 之后是注释
- 每行：日期 或 日期~日期 + 级别(info|warn|urgent) + 标题 | 正文（正文可省略）
- 日期必须真实存在，区间不能反，标题不能为空
- 文件总大小 ≤ 64 KB
"""
import datetime
import os
import re
import sys

try:
    sys.stdout.reconfigure(encoding='utf-8', errors='replace')
except Exception:
    pass

HERE = os.path.dirname(os.path.abspath(__file__))
MAX_BYTES = 64 * 1024
LEVELS = ('info', 'warn', 'urgent')
LINE_RE = re.compile(r'^\s*(\d{4}-\d{2}-\d{2})(?:\s*~\s*(\d{4}-\d{2}-\d{2}))?\s+(\w+)\s+(.+?)\s*$')


def valid_date(s):
    try:
        datetime.date.fromisoformat(s)
        return True
    except ValueError:
        return False


def main():
    path = os.path.join(HERE, 'notices.txt')
    if not os.path.exists(path):
        print('  notices.txt 不存在')
        return 1
    size = os.path.getsize(path)
    if size > MAX_BYTES:
        print('  ✗ notices.txt 太大（%d 字节，上限 %d）' % (size, MAX_BYTES))
        return 1
    bad = 0
    ok = 0
    with open(path, encoding='utf-8') as f:
        for ln, line in enumerate(f, 1):
            s = line.strip()
            if not s or s.startswith('#'):
                continue
            s = s.split('#')[0].strip()
            if not s:
                continue
            m = LINE_RE.match(s)
            if not m:
                print('  ✗ 第%d行看不懂：%s' % (ln, s[:80]))
                bad += 1
                continue
            d1, d2, lvl, rest = m.group(1), m.group(2), m.group(3), m.group(4)
            if not valid_date(d1):
                print('  ✗ 第%d行日期不存在：%s' % (ln, d1))
                bad += 1
                continue
            if d2 and not valid_date(d2):
                print('  ✗ 第%d行结束日期不存在：%s' % (ln, d2))
                bad += 1
                continue
            if d2 and d2 < d1:
                print('  ✗ 第%d行日期区间反了：%s ~ %s' % (ln, d1, d2))
                bad += 1
                continue
            if lvl not in LEVELS:
                print('  ✗ 第%d行级别不认识：%s（只允许 %s）' % (ln, lvl, '/'.join(LEVELS)))
                bad += 1
                continue
            title = rest.split('|')[0].strip()
            if not title:
                print('  ✗ 第%d行缺标题' % ln)
                bad += 1
                continue
            ok += 1
    if bad:
        print('  notices.txt 校验未通过：%d 行有问题，%d 行正常' % (bad, ok))
        return 1
    print('  notices.txt 校验通过：%d 条公告（%d 字节）' % (ok, size))
    return 0


if __name__ == '__main__':
    sys.exit(main())
