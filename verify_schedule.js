var fs0 = require('fs');
var PAGE_CANDIDATES = ['宿迁职业技术学院作息时间表.html', 'index.html'];
var PAGE = PAGE_CANDIDATES.filter(function(f){ return fs0.existsSync(f); })[0] || 'index.html';
// 验证 index.html 新增的"多套作息模板 + 特殊日解析"逻辑
// 提取页面内数据区代码（不依赖 DOM），在沙箱中 eval，逐项断言
const fs = require('fs');
const html = fs.readFileSync(PAGE, 'utf8');

// 提取数据区：从 START 定义到 stateText（含 resolveSchedule / buildSegments / stateAt / countdown）
const startIdx = html.indexOf('var START = 7*60+30');
const endIdx = html.indexOf('function stateText(');
if (startIdx < 0 || endIdx < 0 || endIdx <= startIdx) {
  throw new Error('页面锚点没找到，数据区提取失败：start=' + startIdx + ', end=' + endIdx);
}
let code = html.slice(startIdx, endIdx);

// 沙箱执行
const vm = require('node:vm');
const sandbox = {};
vm.createContext(sandbox);
vm.runInContext(code, sandbox, { filename: 'index-data.js' });

let pass = 0, fail = 0;
function assert(name, cond, extra) {
  if (cond) { pass++; console.log('  ✓ ' + name); }
  else { fail++; console.log('  ✗ ' + name + (extra ? '  → ' + extra : '')); }
}

// ---- 1. resolveSchedule 星期规则 ----
const R = sandbox.resolveSchedule, SCH = sandbox.SCHEDULES;
assert('周四 → weekday', R(new Date('2026-09-24T10:00:00')) === SCH.weekday);
assert('周六 → saturday', R(new Date('2026-09-26T10:00:00')) === SCH.saturday);
assert('周日 → sunday', R(new Date('2026-09-27T10:00:00')) === SCH.sunday);
assert('周一 → weekday', R(new Date('2026-09-28T10:00:00')) === SCH.weekday);

// ---- 2. SPECIAL 特殊日覆盖优先 ----
const before = JSON.stringify(sandbox.SPECIAL);
sandbox.SPECIAL['2026-10-01'] = 'holiday';
sandbox.SPECIAL['2026-10-03'] = 'weekday'; // 周六调休补课
if (R(new Date('2026-10-01T10:00:00')) !== SCH.holiday){
  console.log('  [debug] SPECIAL keys =', JSON.stringify(sandbox.SPECIAL),
              '| 生成的 key =', '2026-10-01');
}
assert('特殊日(周四) → holiday 覆盖', R(new Date('2026-10-01T10:00:00')) === SCH.holiday);
assert('特殊日(周六补课) → weekday 覆盖', R(new Date('2026-10-03T10:00:00')) === SCH.weekday);
assert('未覆盖的周六(10-10?) → 走星期规则', R(new Date('2026-10-10T10:00:00')) === SCH.saturday);
sandbox.SPECIAL = JSON.parse(before);

// ---- 3. 模板数据正确性 ----
const WT = SCH.weekday.tracks, ST = SCH.saturday.tracks, SU = SCH.sunday.tracks, HT = SCH.holiday.tracks;
assert('4 套模板各 4 个学院', [WT, ST, SU, HT].every(t => t.length === 4));
assert('周六 4 学院统一 8:00 上课', ST.every(t => t.times[0] === '8:00-8:45'));
assert('周六 4 学院 close=19:00', ST.every(t => t.close === '19:00'));
assert('周六 4 学院 rest=[5..12]', ST.every(t => JSON.stringify(t.rest) === JSON.stringify([5,6,7,8,9,10,11,12])));
assert('周六通识教育与其他学院同表', ST[2].times.join() === ST[0].times.join());
assert('周日 close 沿用周内', SU[0].close === WT[0].close && SU[3].close === WT[3].close);
assert('周日白天 rest=[0..8]', SU.every(t => JSON.stringify(t.rest) === JSON.stringify([0,1,2,3,4,5,6,7,8])));
assert('周日晚自习沿用周内(晚一晚二晚三)', SU[0].times[10] === WT[0].times[10] && SU[2].times[12] === WT[2].times[12]);
assert('周日白天段 = 7:30-晚休开始', SU[0].times[0] === '7:30-' + WT[0].times[9].split('-')[0]);
assert('holiday close=19:00 全休息', HT.every(t => t.close === '19:00' && t.rest.length === 13));
assert('weekday 无 rest 标记', WT.every(t => !t.rest));

// ---- 4. buildSegments / stateAt 状态机 ----
const buildSegments = sandbox.buildSegments, stateAt = sandbox.stateAt;
function stAt(i, hhmm){
  return stateAt(i, (parseInt(hhmm.split(':')[0])*60 + parseInt(hhmm.split(':')[1])));
}
// 手动模拟 applySchedule：TRACKS/SEGS 赋值为指定模板
function useTemplate(tpl){
  sandbox.TRACKS = tpl;
  sandbox.SEGS = tpl.map(buildSegments);
}
useTemplate(ST);
assert('周六上午 9:00 → 第二节课(am)', stAt(2, '09:00').cat === 'am');
assert('周六下午 15:00 → 休息(free)', stAt(2, '15:00').cat === 'free');
assert('周六 18:30 → 休息(free)', stAt(0, '18:30').cat === 'free');
assert('周六 19:30 → 已关寝(closed)', stAt(0, '19:30').cat === 'closed');
useTemplate(SU);
assert('周日上午 10:00 → 休息(free)', stAt(1, '10:00').cat === 'free');
assert('周日 18:00 → 晚休(eve，晚休单独显示)', stAt(0, '18:00').cat === 'eve');
assert('周日 18:40 → 晚一(night)', stAt(0, '18:40').cat === 'night');
assert('周日 21:20 → 就寝准备(prep)', stAt(2, '21:20').cat === 'prep');
useTemplate(HT);
assert('放假中午 12:00 → 休息(free)', stAt(3, '12:00').cat === 'free');
assert('放假 20:00 → 已关寝(closed)', stAt(3, '20:00').cat === 'closed');

// ---- 5. countdown 休息段不提示 ----
const countdown = sandbox.countdown;
useTemplate(ST);
const cdSat = countdown(0, 15*60, 15*3600); // 周六 15:00
assert('周六休息段无倒计时', cdSat === null);
useTemplate(SU);
const cdSun = countdown(0, 18*60+40, (18*60+40)*60); // 周日 18:40 晚一
assert('周日晚上课中倒计时存在', cdSun !== null && cdSun.kind === 'end');

// ---- 6. parseCalendar 单日行必须校验日期 ----
const PC = sandbox.parseCalendar;
const badDay = PC('2026-13-01 holiday 元旦');
assert('parseCalendar 坏日期单日行 → bad=1（不再静默入表）', badDay.bad === 1 && badDay.table['2026-13-01'] === undefined,
       'bad=' + badDay.bad + ' table=' + JSON.stringify(badDay.table));
const goodDay = PC('2026-10-01 holiday 国庆');
assert('parseCalendar 正常单日行 → bad=0 且入表', goodDay.bad === 0 && goodDay.table['2026-10-01'] === 'holiday',
       'bad=' + goodDay.bad);

// ---- 7. holidayCountdown 跳过坏日期键 ----
sandbox.SPECIAL = { '2026-13-01': 'holiday', '2026-12-25': 'holiday' };
const hcSkip = sandbox.holidayCountdown(new Date('2026-01-01T12:00:00'));
assert('holidayCountdown 跳过坏日期键并找到最近合法假期',
       !!(hcSkip && hcSkip.date === '2026-12-25'), 'hc=' + JSON.stringify(hcSkip));
sandbox.SPECIAL = JSON.parse(before);

// ---- 7b. 绿色放假倒计时显示窗口：距离放假 ≤ 7 天（含当天）才显示 ----
const hcl = sandbox.holidayCdLabel;
assert('倒计时 8 天 → 不显示', hcl({days:8, tpl:'holiday'}) === '', hcl({days:8, tpl:'holiday'}));
assert('倒计时 7 天 → 显示', hcl({days:7, tpl:'holiday'}) === '距离放假还有 7 天', hcl({days:7, tpl:'holiday'}));
assert('倒计时 1 天（调休周六）→ 带「下午开始」',
       hcl({days:1, tpl:'saturday'}) === '距离放假还有 1 天（下午开始）', hcl({days:1, tpl:'saturday'}));
assert('当天 holiday → 今天放假', hcl({days:0, tpl:'holiday'}) === '今天放假', hcl({days:0, tpl:'holiday'}));
assert('当天 saturday → 今天下午开始放假',
       hcl({days:0, tpl:'saturday'}) === '今天下午开始放假', hcl({days:0, tpl:'saturday'}));
assert('没有假期（null）→ 不显示', hcl(null) === '', String(hcl(null)));

// ---- 7b2. 公告 parseNotices / activeNotices ----
const PN = sandbox.parseNotices;
const pn = PN('# 注释\n2026-12-18~2026-12-19 warn 图书馆闭馆 | 18–19 日电路检修，自习请到三教\n2026-12-22 info 元旦调课通知 | 12/31 下午不上课\n2026-12-25 urgent 紧急停课 | # 直接放假\n2026-13-01 info 坏日期 | x\n2026-12-24 panic 未知级别 | x\n2026-12-24 info | 无标题');
assert('parseNotices 合法 3 条 + 坏行 3 条', pn.items.length === 3 && pn.bad === 3, 'items=' + pn.items.length + ' bad=' + pn.bad);
const pn0 = pn.items[0];
assert('parseNotices 区间/级别/标题/正文',
       pn0.s === '2026-12-18' && pn0.e === '2026-12-19' && pn0.level === 'warn'
       && pn0.title === '图书馆闭馆' && pn0.body === '18–19 日电路检修，自习请到三教', JSON.stringify(pn0));
const pn1 = pn.items[1];
assert('parseNotices 单日 → e=s',
       pn1.s === '2026-12-22' && pn1.e === '2026-12-22' && pn1.level === 'info', JSON.stringify(pn1));
const pn2 = pn.items[2];
assert('parseNotices 行尾 # 注释被剥掉',
       pn2.level === 'urgent' && pn2.title === '紧急停课' && pn2.body === '', JSON.stringify(pn2));
assert('activeNotices 区间内命中', sandbox.activeNotices(pn.items, '2026-12-18').length === 1);
assert('activeNotices 区间外不命中', sandbox.activeNotices(pn.items, '2026-12-20').length === 0);
assert('activeNotices 单日当天命中', sandbox.activeNotices(pn.items, '2026-12-22').length === 1);

// ---- 7c. 「今天按」手动覆盖只对当天有效（隔天作废并清掉） ----
const ovStore = {};
sandbox.safeGet = function(k){ return Object.prototype.hasOwnProperty.call(ovStore, k) ? ovStore[k] : null; };
sandbox.safeSet = function(k, v){ ovStore[k] = String(v); };
const todayKey = sandbox.calKey(new Date());
ovStore['sqzy-today'] = todayKey + '|holiday';
assert('todayOverride 当天覆盖生效', sandbox.todayOverride() === 'holiday', sandbox.todayOverride());
ovStore['sqzy-today'] = '2000-01-01|holiday';
assert('todayOverride 隔天覆盖自动作废', sandbox.todayOverride() === '', sandbox.todayOverride());
assert('todayOverride 作废后把 key 清成 auto', ovStore['sqzy-today'] === 'auto', ovStore['sqzy-today']);
ovStore['sqzy-today'] = 'holiday';
assert('todayOverride 老版裸值（无日期）作废', sandbox.todayOverride() === '', sandbox.todayOverride());
ovStore['sqzy-today'] = todayKey + '|bogus';
assert('todayOverride 未知模板不生效', sandbox.todayOverride() === '', sandbox.todayOverride());
delete sandbox.safeGet;
delete sandbox.safeSet;

// ---- 8. nextClassSeg：休息段之后找下一节课程（checkNotify 与 countdown 共用） ----
const nextClassSeg = sandbox.nextClassSeg;
useTemplate(SU);
const nxSun = nextClassSeg(sandbox.SEGS[0], sandbox.toMin('7:30'));
const wantSunS = sandbox.toMin(sandbox.TRACKS[0].times[10].split('-')[0]);
assert('nextClassSeg 周日白天跳过休息/晚休 → 晚一（cat=night）',
       !!(nxSun && nxSun.cat === 'night' && nxSun.s === wantSunS),
       'g=' + JSON.stringify(nxSun) + ' wantS=' + wantSunS);
useTemplate(ST);
assert('nextClassSeg 周六下午无课 → null',
       nextClassSeg(sandbox.SEGS[0], sandbox.toMin('11:30')) === null);

console.log('\n结果: ' + pass + ' 通过, ' + fail + ' 失败');
process.exit(fail ? 1 : 0);
//（注：内容由AI生成）
