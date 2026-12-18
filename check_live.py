# -*- coding: utf-8 -*-
"""发布之后核验线上：网页和 version.txt 跟本地是否一致、下载链接是否可用。

用法: python check_live.py
"""
import base64, hashlib, json, os, re, sys, time, urllib.parse, urllib.request

try:
    sys.stdout.reconfigure(encoding='utf-8', errors='replace')
except Exception:
    pass

RAW = 'https://gitee.com/xyz-225648/sqbwzxsj/raw/master/'
REL = 'https://gitee.com/xyz-225648/sqbwzxsj/releases/download/'
API_PAGE = 'https://gitee.com/api/v5/repos/xyz-225648/sqbwzxsj/contents/index.html?ref=master'
UA = {'User-Agent': 'Mozilla/5.0 (Windows NT 10.0; Win64; x64) Chrome/120.0.0.0 Safari/537.36',
      'Cache-Control': 'no-cache'}
PAGE = '宿迁职业技术学院作息时间表.html'
bad = []


def get(url, tries=6, timeout=60):
    """码云 CDN 刚推完会 451 / 缓存慢一拍，所以带时间戳重试"""
    for i in range(tries):
        try:
            req = urllib.request.Request(
                url + ('&' if '?' in url else '?') + 't=%d' % int(time.time() * 1000), headers=UA)
            with urllib.request.urlopen(req, timeout=timeout) as r:
                return r.read()
        except Exception as exc:
            print('    第%d次取不到（%s），6 秒后重试' % (i + 1, getattr(exc, 'code', exc)))
            time.sleep(6)
    return None


def get_once(url, timeout=60):
    """只试一次（不重试）：给"来源链"用，别在一个注定拿不到的来源上耗 36 秒"""
    try:
        req = urllib.request.Request(url, headers=UA)
        with urllib.request.urlopen(req, timeout=timeout) as r:
            return r.read()
    except Exception:
        return None


def get_fresh(url, want_text, tries=6, wait=10):
    """读线上文件，内容还没跟上的时候等一等再读。
    码云 raw 有 CDN 缓存：刚合并完常见「还是上一版」，几十秒后才变成新的。
    以前只在网络异常时重试，内容陈旧就直接判 FAIL —— 于是刚发完版就报红。
    真的不对的文件等再久也不会变，所以这个等待不会掩盖问题。"""
    body = None
    for i in range(tries):
        body = get_once(url)
        if body is not None and body.decode('utf-8', 'replace').strip() == want_text.strip():
            return body, True
        if i < tries - 1:
            print('    线上内容还没跟上（第 %d 次），%d 秒后再看' % (i + 1, wait))
            time.sleep(wait)
    return body, False


def say(ok_flag, text):
    print('  %s %s' % ('✓' if ok_flag else '✗', text))
    if not ok_flag:
        bad.append(text)


try:
    local_page = open(PAGE, 'rb').read()
except Exception as _e:
    say(False, '本地页面 %s 读不到（%r）' % (PAGE, _e))
    local_page = None
try:
    local_ver = open('release/version.txt', encoding='utf-8').read().strip()
except Exception as _e:
    say(False, 'release/version.txt 读不到（%r）' % (_e,))
    local_ver = ''
_page_src = local_page.decode('utf-8') if local_page else ''
_app_m = re.search(r"var APP_VERSION = '([^']+)'", _page_src)
app_v = _app_m.group(1) if _app_m else '?'
_tag = re.search(r"var RELEASE_TAG = '([^']+)'", _page_src)
tag = _tag.group(1) if _tag else app_v

# 程序本体版本与页面版本分开算：exe 读 app.py 的 SHELL_VERSION，apk 读 AndroidManifest 的
# versionName。只有重打安装包才升它们；纯页面 / 数据变更只升页面版本（version.txt）。
_shell_m = None
try:
    _shell_m = re.search(r"SHELL_VERSION = '([^']+)'", open('app.py', encoding='utf-8').read())
except Exception as _e:
    say(False, 'app.py 读不到（%r）' % (_e,))
shell_ver = ('v' + _shell_m.group(1).lstrip('v')) if _shell_m else '?'
_manifest = ''
try:
    _manifest = open('.apkbuild/app/AndroidManifest.xml', encoding='utf-8').read()
except Exception as _e:
    say(False, '.apkbuild/app/AndroidManifest.xml 读不到（%r）' % (_e,))
_man_m = re.search(r'android:versionName="([^"]+)"', _manifest)
apk_manifest_ver = ('v' + _man_m.group(1).lstrip('v')) if _man_m else '?'
if shell_ver != app_v:
    print('    · 页面版本 %s 与程序本体版本 %s 不同（已分开算：页面走热更新，程序本体才提示重下）' % (app_v, shell_ver))

# 页面本体跟两个壳的取法保持一致：发行版附件 → contents API → raw。
# 码云 raw 对 >~25 KB 的文件返回 451「The content may contain violation information」
# （实测 ≤24 KB 正常、≥39 KB 被挡，跟内容无关），页面有 148 KB —— 只查 raw 会一直假失败，
# 而且测不出用户到底拿不拿得到新页面。
_chain = [('发行版附件', REL + tag + '/index.html'),
          ('contents API', API_PAGE),
          ('raw', RAW + 'index.html')]
src, live_page = '(取不到)', b''
for _label, _url in _chain:
    _body = get_once(_url)
    if not _body:
        continue
    if _label == 'contents API':
        try:
            _body = base64.b64decode(json.loads(_body.decode('utf-8'))['content'].replace(chr(10), ''))
        except Exception:
            continue
    if _body:
        src, live_page = _label, _body
        break
say(live_page == local_page and local_page is not None,
    '线上页面可取且与本地一致（来源 %s，%d 字节，md5 %s）'
    % (src, len(local_page or b''), hashlib.md5(local_page or b'').hexdigest()[:10]))
if src != '发行版附件':
    say(False, '发行版附件 index.html 拿不到 —— 发布时要把 release/index.html 也传成发行版附件（自动更新第一来源）')
if src != 'raw':
    print('    · 码云 raw 取不到 index.html（大文件被 451 挡）；壳会自动走发行版附件 / contents API')
_ver_body, ok_ver = get_fresh(RAW + 'version.txt', local_ver)
live_ver = (_ver_body or b'').decode('utf-8', 'replace').strip()
say(ok_ver, '线上 version.txt 与本地一致：%s' % live_ver[:80])
m = re.search(r'\{.*\}', live_ver, re.S)
live_v = '?'
if m:
    # 线上返回的 JSON 可能残缺：解析不出就按 '?' 计一条 bad，不能让脚本自己崩掉
    try:
        _lv = json.loads(m.group(0))
        live_v = _lv.get('v', '?') if isinstance(_lv, dict) else '?'
    except Exception:
        live_v = '?'
say(live_v == app_v, '线上版本号 %s == 页面 APP_VERSION %s' % (live_v, app_v))

# 发布后必须同步更新 README（用户要求，也踩过：README 落后过两版）——这里机械校验，不靠记性
_readme = None
try:
    _readme = re.search(r'当前版本：\*\*(v[0-9.]+)\*\*', open('README.md', encoding='utf-8').read())
except Exception as _e:
    say(False, 'README.md 读不到（%r）' % (_e,))
say(bool(_readme) and _readme.group(1) == app_v,
    'README 当前版本 %s == 页面 APP_VERSION %s' % ((_readme.group(1) if _readme else '没写'), app_v))
try:
    local_prog = open('release/program.txt', encoding='utf-8').read().strip()
except Exception as _e:
    say(False, 'release/program.txt 读不到（%r）' % (_e,))
    local_prog = ''
_prog_body, ok_prog = get_fresh(RAW + 'program.txt', local_prog)
live_prog = (_prog_body or b'').decode('utf-8', 'replace').strip()
say(ok_prog, '线上 program.txt 与本地一致：%s' % live_prog[:80])
mp = re.search(r'\{.*\}', live_prog, re.S)
prog = {}
prog_tag = tag
if mp:
    try:
        _pj = json.loads(mp.group(0))
        prog = _pj if isinstance(_pj, dict) else {}
    except Exception:
        prog = {}
if prog:
    say(prog.get('exe') == shell_ver and prog.get('apk') == apk_manifest_ver,
        'program.txt 里的程序本体版本 == 壳版本（exe %s / apk %s，app.py %s / manifest %s）'
        % (prog.get('exe'), prog.get('apk'), shell_ver, apk_manifest_ver))
    say(prog.get('tag') == prog.get('exe') == prog.get('apk'),
        'program.txt 的 tag 与 exe/apk 版本一致（%s）' % prog.get('tag'))
    # 清单必须带完整的 sha256/size：null 会让「一键更新」退化成下载但不校验
    _p_miss = ([k for k in ('exeSha256', 'apkSha256')
                if not isinstance(prog.get(k), str) or len(prog.get(k) or '') != 64]
               + [k for k in ('exeSize', 'apkSize')
                  if not isinstance(prog.get(k), (int, float))])
    say(not _p_miss, 'program.txt 的 sha256/size 齐全（缺：%s）' % (', '.join(_p_miss) or '无'))
    if prog.get('tag'):
        prog_tag = prog.get('tag')
    # README 顶部的「程序本体」版本也要跟 program.txt 的 tag 对齐（页面版本单独一行已经验过）
    _readme_shell = None
    try:
        _readme_shell = re.search(r'程序本体：\*\*(v[0-9.]+)\*\*', open('README.md', encoding='utf-8').read())
    except Exception:
        _readme_shell = None      # 读不到前面已经计过 bad，这里不重复报
    say(not _readme_shell or _readme_shell.group(1) == prog.get('tag', ''),
        'README 程序本体 %s == program.txt tag %s'
        % ((_readme_shell.group(1) if _readme_shell else '没写'), prog.get('tag')))
else:
    say(False, '线上 program.txt 解析不出 JSON')
for label, ext in (('安卓安装包', 'apk'), ('Windows 程序', 'exe')):
    name = '宿迁职业技术学院作息时间表.' + ext
    sha_key = ext + 'Sha256'          # apkSha256 / exeSha256
    # 先看本地：本地没有且 program.txt 该包 sha 缺省 → 直接跳过核验，零网络开销。
    # 别先 get() 下载线上附件：单包发布场景那个 URL 注定 404，
    # get 带 6 次重试 + 每次 6 秒等待，白等最多约 7 分钟。
    try:
        local = open(name, 'rb').read()
    except Exception as _e:
        if prog.get(sha_key):
            # program.txt 里写了 sha（发布时机上存在这个包），本地缺就是缺发布物
            say(False, '%s 本地文件 %s 读不到（%r）—— program.txt 里有 %s，本地必须放一份'
                % (label, name, _e, sha_key))
        else:
            # 与 sha/size 缺省的新语义对齐：program.txt 没给 sha，本地没有就不核验
            print('  · 跳过 %s 核验（本地没有 %s，program.txt 的 %s 缺省）' % (label, name, sha_key))
        continue
    data = get(REL + prog_tag + '/' + urllib.parse.quote(name))
    say(data == local, '%s 下载可用且与本地一致（tag %s，md5 %s）'
        % (label, prog_tag, hashlib.md5(local).hexdigest()[:10]))

# 闸门：APK 内部的 versionName 必须等于 program.txt 里的 apk 版本
# （v2.3.2 发布时 APK 编译失败、附件仍是旧构建，但哈希一致，所以只有比版本号才拦得住）
import glob as _glob, subprocess as _sub
_aapt = _glob.glob(os.path.join(".apkbuild", "tools", "sdk", "build-tools", "*", "aapt2.exe"))
_apk = "宿迁职业技术学院作息时间表.apk"
if _aapt and os.path.exists(_apk):
    try:
        _out = _sub.run([_aapt[0], "dump", "badging", _apk], capture_output=True, text=True,
                        encoding="utf-8", errors="replace").stdout
        _m = __import__("re").search(r"versionName=.(\d+\.\d+\.\d+)", _out or "")
        _vn = _m.group(1) if _m else "?"
        _want = (prog.get('apk') or apk_manifest_ver).lstrip('v')
        say(_vn == _want, "APK 内部版本 %s == program.txt apk 版本 %s" % (_vn, _want))
    except Exception as _e:
        say(False, "APK 版本核验失败：%r" % (_e,))
else:
    print("  · 跳过 APK 版本核验（本机没有 aapt2 或没有 apk 文件）")
print('  check_live: %s' % ('PASS' if not bad else 'FAIL'))
sys.exit(1 if bad else 0)