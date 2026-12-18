# -*- coding: utf-8 -*-
"""独立更新器：下载新安装包 → 校验 → 等旧进程退出 → .old 备份 → 原位置替换（失败回滚）→ 启动新程序 → 自我删除。

主程序把更新器从自身释放出来后用下面参数启动：
    sqzy_updater.exe --url <下载直链> --sha256 <sha256> --target <旧exe路径> [--version <版本>]
                     [--file <已下载并校验过的包>] [--wait-pid <pid>]...
--file 给的包存在且 sha256 对得上就直接复用，跳过重复下载（主程序 /download 已经下过一遍）。
--wait-pid 可多次：等这些 PID 自己退出（最多 30 秒），超时才只对这些 PID taskkill /F。

替换流程（参考 March7thAssistant 更新器的做法）：
  1. target → target.old（同目录 rename，原子；rename 失败 = 文件还被占用，重试后弹提示）；
  2. 新包 → target（同盘 os.replace；跨盘先拷到 target.new 再 rename）；
  3. 任一步失败 → target.old 回滚回 target，重新启动旧程序；
  4. 成功后启动新版；target.old 交给 delete_self 的 vbs 延迟删（app 启动时也会清残留）。
"""
import argparse
import hashlib
import os
import shutil
import subprocess
import sys
import tempfile
import time

LOG = os.path.join(tempfile.gettempdir(), 'sqzy_updater.log')


def log(text):
    try:
        with open(LOG, 'a', encoding='utf-8') as f:
            f.write('%s %s\n' % (time.strftime('%H:%M:%S'), text))
    except Exception:
        pass


def alert(text):
    """更新失败时给用户一个看得见的提示（更新器本身没有窗口）。"""
    try:
        import ctypes
        ctypes.windll.user32.MessageBoxW(None, text, '宿迁职业技术学院作息时间表 · 更新', 0x10)
    except Exception:
        pass


def sha256_of(path):
    h = hashlib.sha256()
    with open(path, 'rb') as f:
        for chunk in iter(lambda: f.read(1 << 20), b''):
            h.update(chunk)
    return h.hexdigest()


def download(url, dest):
    import urllib.request
    req = urllib.request.Request(url, headers={'User-Agent': 'sqzy-updater/1.0'})
    with urllib.request.urlopen(req, timeout=120) as r, open(dest, 'wb') as f:
        while True:
            chunk = r.read(1 << 16)
            if not chunk:
                break
            f.write(chunk)
    return os.path.getsize(dest)


def wait_pids_exit(pids, timeout_s=30.0):
    """等这些 PID 自己退出（不引 psutil：OpenProcess(SYNCHRONIZE) + WaitForSingleObject）。
    30 秒还没退的，只对这些 PID taskkill /F —— 不再按映像名把整组进程全杀掉。"""
    pids = [int(p) for p in (pids or []) if str(p).isdigit()]
    if not pids:
        time.sleep(1.5)                   # 没给 PID 的老式调用：退回固定延迟
        return
    try:
        import ctypes
        from ctypes import wintypes
        SYNCHRONIZE = 0x00100000
        k32 = ctypes.windll.kernel32
        k32.OpenProcess.restype = wintypes.HANDLE
        k32.OpenProcess.argtypes = [wintypes.DWORD, wintypes.BOOL, wintypes.DWORD]
        k32.WaitForSingleObject.argtypes = [wintypes.HANDLE, wintypes.DWORD]
        k32.WaitForSingleObject.restype = wintypes.DWORD
        k32.CloseHandle.argtypes = [wintypes.HANDLE]
        handles = []
        for pid in pids:
            h = k32.OpenProcess(SYNCHRONIZE, False, pid)
            if h:
                handles.append((pid, h))
        deadline = time.time() + timeout_s
        for pid, h in handles:
            ms = max(0, int((deadline - time.time()) * 1000))
            rc = k32.WaitForSingleObject(h, ms)
            if rc != 0:                    # 0 = WAIT_OBJECT_0：已退出
                log('pid %s still alive after wait, killing' % pid)
                try:
                    subprocess.run(['taskkill', '/PID', str(pid), '/F'],
                                   capture_output=True, timeout=20)
                except Exception:
                    pass
        for pid, h in handles:
            try:
                k32.CloseHandle(h)
            except Exception:
                pass
    except Exception as exc:
        log('wait_pids_exit error %r' % (exc,))
        time.sleep(1.5)


def kill_old(target):
    name = os.path.basename(target)
    try:
        subprocess.run(['taskkill', '/IM', name, '/F'],
                       capture_output=True, timeout=20)
    except Exception:
        pass


def replace_with_backup(src, target, tries=20):
    """target → target.old（原子 rename，顺带当「是否被占用」的探测）→ 新版就位。
    失败时把 .old 回滚回 target 并返回 (False, 原因)。"""
    old = target + '.old'
    newp = target + '.new'
    moved = False
    for i in range(tries):
        try:
            os.replace(target, old)
            moved = True
            break
        except Exception:
            time.sleep(0.5)
    if not moved:
        return False, 'busy'
    ok = False
    try:
        os.replace(src, target)            # 同盘：原子 rename
        ok = True
    except Exception:
        try:                               # 跨盘（%TEMP% 和程序不在一个盘）：先拷到同目录再 rename
            shutil.copyfile(src, newp)
            os.replace(newp, target)
            ok = True
        except Exception as exc:
            log('place new failed: %r' % (exc,))
            try:
                os.remove(newp)
            except Exception:
                pass
    if not ok:
        try:
            os.replace(old, target)        # 回滚
        except Exception as exc:
            log('rollback failed: %r' % (exc,))
        return False, 'place'
    return True, ''


def delete_self(old_path=''):
    """更新器自我删除：直接 spawn 的 cmd 会随父进程退出被杀掉，
    所以写一个小 vbs，由 wscript 在父进程退出后继续执行删除。
    顺带把旧版备份 <target>.old 一起删掉（延迟 3 秒，等新程序 / 杀软放手）。"""
    me = os.path.abspath(sys.argv[0])
    vbs = os.path.join(tempfile.gettempdir(), 'sqzy_del.vbs')
    old_del = ''
    if old_path:
        old_del = ' & del /f /q ""%s"" >nul 2>nul' % old_path
    try:
        with open(vbs, 'w', encoding='gbk', newline='\r\n') as f:
            # 先 ping 3 秒等更新器进程完全退出、文件解锁，再删更新器和 vbs 自己
            f.write('CreateObject("WScript.Shell").Run '
                    '"cmd /c ping -n 4 127.0.0.1 >nul & del /f /q ""%s"" >nul 2>nul%s & del /f /q ""%s"" >nul 2>nul", 0, False\r\n'
                    % (me, old_del, vbs))
        subprocess.Popen(['wscript.exe', vbs], creationflags=0x08000000, close_fds=True)
    except Exception:
        pass


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--url', required=True)
    ap.add_argument('--sha256', required=True)
    ap.add_argument('--target', required=True)
    ap.add_argument('--version', default='')
    # 主程序 /download 已经下载并校验过的包：给路径就直接复用，跳过重复下载
    ap.add_argument('--file', default='')
    # 主程序 /apply 传进来的：GUI 进程 PID + 助手进程 PID —— 等它们自己退出再替换
    ap.add_argument('--wait-pid', action='append', type=int, default=[])
    args = ap.parse_args()

    log('updater start target=%s version=%s wait=%r' % (args.target, args.version, args.wait_pid))

    def restart_old(why):
        """失败兜底：旧程序已经退出（/apply 后 /quit 了），把旧版重新拉起来，别让用户面对一个没了的 app。"""
        log('restart old after failure (%s)' % why)
        try:
            subprocess.Popen([args.target])
        except Exception as exc:
            log('restart old failed: %r' % (exc,))

    tmp = os.path.join(tempfile.gettempdir(), 'sqzy_new.exe')
    reuse = False
    if args.file and os.path.exists(args.file):
        got = sha256_of(args.file).lower()
        if got == (args.sha256 or '').lower():
            tmp = args.file
            reuse = True
            log('reuse pre-checked file %s' % args.file)
        else:
            log('--file sha256 mismatch: %s != %s, re-download' % (got, args.sha256))
    if not reuse:
        okdl = False
        for attempt in range(3):
            try:
                download(args.url, tmp)
                okdl = True
                break
            except Exception as exc:
                log('download attempt %d failed: %r' % (attempt + 1, exc))
                time.sleep(1 + attempt)
        if not okdl:
            wait_pids_exit(args.wait_pid)
            alert('下载新版失败，更新已取消。\n请检查网络后重试。')
            restart_old('download failed')
            return 1
        got = sha256_of(tmp).lower()
        if got != (args.sha256 or '').lower():
            log('sha256 mismatch: %s != %s' % (got, args.sha256))
            try:
                os.remove(tmp)
            except Exception:
                pass
            wait_pids_exit(args.wait_pid)
            alert('新版本文件校验没通过（sha256 不符），更新已取消。\n请重试；如仍失败请重新下载安装包。')
            restart_old('sha mismatch')
            return 2

    # 等旧进程自己退出（最多 30 秒，超时只杀这几个 PID）
    wait_pids_exit(args.wait_pid)
    if not args.wait_pid:
        # 老式调用（没传 --wait-pid）：保持原来的按名字强杀，兼容旧页面调用
        kill_old(args.target)

    ok, why = replace_with_backup(tmp, args.target)
    if not ok:
        log('replace failed (%s), new file still at %s' % (why, tmp))
        if why == 'busy':
            alert('旧程序文件被占用（可能杀软正在扫描，或其他程序正开着它），更新没有进行。\n请稍后重试。')
        else:
            alert('替换程序文件失败，已回滚到旧版本。\n请稍后重试，或重新下载安装包。')
        restart_old(why)
        return 3

    log('replace ok, starting %s' % args.target)
    try:
        subprocess.Popen([args.target])
    except Exception as exc:
        log('start failed: %r' % (exc,))
        alert('新版本已就位，但启动失败：%s\n请手动打开程序。' % exc)
    delete_self(args.target + '.old')
    return 0


if __name__ == '__main__':
    sys.exit(main())
