// ============================================================
// 大眼（局部径向放大）像素级验证（M6-05）
// ------------------------------------------------------------
// 目的：单测只能验"映射公式"的性质；**缓冲区读写、覆盖矩形、双线性采样、写回**
//       这些索引/步长相关的部分只在真机上才暴露，肉眼又很难判断对错。
// 做法：把 Kotlin 版 `BeautyProcessor.applyEyeWarp` 的结构逐字移植到 JS，
//       在合成图上跑，然后用"可量化的现象"断言：
//         ① s=0 时逐像素等于输入（恒等）
//         ② s>0 时圆盘外逐像素不变（变形不外溢）
//         ③ 圆心像素不动
//         ④ ★ 环半径向外移 ⇒ 内容被**放大**（方向没写反）
//         ⑤ ★ 圆盘内不会吸进圆盘外的内容（采样不越盘）
//         ⑥ 中心附近的放大率接近 1/(1-s)
// 对照：`--buggy` 把径向系数写成 1 + s(1-t)²（方向反）⇒ ④⑤⑥ 必须失败。
// 运行：node tools/verify-eye-warp.js [--buggy]
// ============================================================

const BUGGY = process.argv.includes('--buggy')

// ---------- 与 BigEyeWarp 对应的纯函数 ----------
const MAX_WARP = 0.30
const RADIUS_RATIO = 0.45

function radialFactor(t, s) {
  const tc = Math.min(1, Math.max(0, t))
  const d = 1 - tc
  // ★ buggy 版把方向写反：采样点跑到圆盘外 ⇒ 变成缩小 + 吸进圆外内容
  return BUGGY ? 1 + s * d * d : 1 - s * d * d
}

function radialSource(t, s) {
  const tc = Math.min(1, Math.max(0, t))
  return tc * radialFactor(tc, s)
}

/** 二分求 g 的反函数（仅用于验证输出半径的期望值） */
function radialSourceInverse(target, s) {
  let lo = 0, hi = 1
  for (let i = 0; i < 60; i++) {
    const mid = (lo + hi) / 2
    if (radialSource(mid, s) < target) lo = mid
    else hi = mid
  }
  return (lo + hi) / 2
}

function samplePointInto(gx, gy, cx, cy, radius, s, out) {
  if (radius <= 0) return false
  const dx = gx - cx, dy = gy - cy
  const dist = Math.sqrt(dx * dx + dy * dy)
  if (dist >= radius) return false
  const f = radialFactor(dist / radius, s)
  out[0] = cx + dx * f
  out[1] = cy + dy * f
  return true
}

function affectedRect(ax, ay, bx, by, radius, width, height) {
  const l = Math.max(0, Math.min(ax, bx) - radius)
  const t = Math.max(0, Math.min(ay, by) - radius)
  const r = Math.min(width, Math.max(ax, bx) + radius)
  const b = Math.min(height, Math.max(ay, by) + radius)
  return [Math.floor(l), Math.floor(t), Math.ceil(r), Math.ceil(b)]
}

// ---------- 与 BeautyProcessor 对应的像素流程 ----------
const clamp255 = (v) => (v <= 0 ? 0 : v >= 255 ? 255 : Math.floor(v + 0.5))
const CHANNEL_SHIFTS = [24, 16, 8, 0]

function sampleBilinear(src, w, h, fx, fy) {
  // ★ 纹素中心约定：像素 i 的中心在 i+0.5，故连续坐标要先减 0.5
  //   （不对齐会引入半像素偏移：圆心不再精确不动，且变形区边界会多吸进约 1 像素外部内容）
  const tx0 = fx - 0.5, ty0 = fy - 0.5
  const x0 = Math.min(w - 1, Math.max(0, Math.floor(tx0)))
  const y0 = Math.min(h - 1, Math.max(0, Math.floor(ty0)))
  const x1 = Math.min(w - 1, x0 + 1)
  const y1 = Math.min(h - 1, y0 + 1)
  const tx = Math.min(1, Math.max(0, tx0 - x0))
  const ty = Math.min(1, Math.max(0, ty0 - y0))
  const p00 = src[y0 * w + x0], p10 = src[y0 * w + x1]
  const p01 = src[y1 * w + x0], p11 = src[y1 * w + x1]
  let result = 0
  for (const shift of CHANNEL_SHIFTS) {
    const c00 = (p00 >>> shift) & 0xFF, c10 = (p10 >>> shift) & 0xFF
    const c01 = (p01 >>> shift) & 0xFF, c11 = (p11 >>> shift) & 0xFF
    const top = c00 + (c10 - c00) * tx
    const bottom = c01 + (c11 - c01) * tx
    const value = clamp255(top + (bottom - top) * ty)
    result = result | (value << shift)
  }
  return result >>> 0
}

/** 与 Kotlin `applyEyeWarp` 同结构：只读写覆盖矩形，读 src 写 out。 */
function applyEyeWarp(pixels, w, h, ax, ay, bx, by, radius, s) {
  if (radius <= 0 || s <= 0) return pixels.slice()
  const rect = affectedRect(ax, ay, bx, by, radius, w, h)
  const rw = rect[2] - rect[0]
  const rh = rect[3] - rect[1]
  if (rw <= 2 || rh <= 2) return pixels.slice()

  const src = new Array(rw * rh)
  for (let y = 0; y < rh; y++) {
    for (let x = 0; x < rw; x++) src[y * rw + x] = pixels[(rect[1] + y) * w + (rect[0] + x)]
  }
  const out = src.slice()
  const sample = [0, 0]

  for (let y = 0; y < rh; y++) {
    const gy = rect[1] + y + 0.5
    for (let x = 0; x < rw; x++) {
      const gx = rect[0] + x + 0.5
      const hit = samplePointInto(gx, gy, ax, ay, radius, s, sample) ||
                  samplePointInto(gx, gy, bx, by, radius, s, sample)
      if (!hit) continue
      out[y * rw + x] = sampleBilinear(src, rw, rh, sample[0] - rect[0], sample[1] - rect[1])
    }
  }

  const result = pixels.slice()
  for (let y = 0; y < rh; y++) {
    for (let x = 0; x < rw; x++) result[(rect[1] + y) * w + (rect[0] + x)] = out[y * rw + x]
  }
  return result
}

// ---------- 测试工具 ----------
const argb = (a, r, g, b) => (((a << 24) | (r << 16) | (g << 8) | b) >>> 0)
const BLACK = argb(255, 0, 0, 0)
const WHITE = argb(255, 255, 255, 255)
const RED = argb(255, 255, 0, 0)

const W = 200, H = 120
// ★ 圆心取"像素中心"（x+0.5 约定）：这样圆心恰好与某个像素中心重合，
//   "圆心像素不动"才是一条精确可验的性质
const CX = 100.5, CY = 60.5
const R = 30
const S = 0.30
const FAR_X = 1000   // 第二只眼睛放到很远处，避免干扰单眼用例

let passed = 0, failed = 0
function check(name, ok, detail) {
  if (ok) { passed++; console.log(`  ✅ ${name}${detail ? '  ' + detail : ''}`) }
  else { failed++; console.log(`  ❌ ${name}${detail ? '  ' + detail : ''}`) }
}

function blank() { return new Array(W * H).fill(BLACK) }

/** 以 (CX,CY) 为圆心、半径为 ringR 的细环涂成 red。 */
function withRing(img, ringR, color = RED) {
  for (let y = 0; y < H; y++) {
    for (let x = 0; x < W; x++) {
      const d = Math.sqrt((x + 0.5 - CX) ** 2 + (y + 0.5 - CY) ** 2)
      if (Math.abs(d - ringR) <= 0.5) img[y * W + x] = color
    }
  }
  return img
}

/**
 * red 通道的**能量加权平均半径** —— 即环变形后落在哪个半径上。
 *
 * ★ 不能用"重心坐标到圆心的距离"：对称圆环的重心就是圆心，那个量恒等于 0，
 *   完全测不出半径（第一版脚本就踩了这个坑，误报成"放大方向反了"）。
 *   对径向对称的图案，正确的统计量是"到圆心的平均距离"。
 */
function redMeanRadius(img) {
  let sum = 0, sd = 0
  for (let y = 0; y < H; y++) {
    for (let x = 0; x < W; x++) {
      const r = (img[y * W + x] >>> 16) & 0xFF
      if (r <= 0) continue
      const d = Math.sqrt((x + 0.5 - CX) ** 2 + (y + 0.5 - CY) ** 2)
      sum += r
      sd += r * d
    }
  }
  if (sum === 0) return -1
  return sd / sum
}

console.log('=== 大眼（局部径向放大）像素级验证 ===')
console.log(`参数：画面 ${W}x${H}，圆心 (${CX},${CY})，半径 ${R}，s=${S}${BUGGY ? '  【--buggy 对照：径向方向反】' : ''}`)
console.log('')

// ① s=0 恒等
{
  const src = withRing(blank(), 15)
  const out = applyEyeWarp(src, W, H, CX, CY, FAR_X, CY, R, 0)
  let diff = 0
  for (let i = 0; i < src.length; i++) if (src[i] !== out[i]) diff++
  check('s=0 时逐像素等于输入（恒等）', diff === 0, `差异像素=${diff}`)
}

// ② 圆盘外逐像素不变
{
  const src = withRing(blank(), 15)
  const out = applyEyeWarp(src, W, H, CX, CY, FAR_X, CY, R, S)
  let outsideDiff = 0, insideDiff = 0
  for (let y = 0; y < H; y++) {
    for (let x = 0; x < W; x++) {
      const d = Math.sqrt((x + 0.5 - CX) ** 2 + (y + 0.5 - CY) ** 2)
      const i = y * W + x
      if (src[i] === out[i]) continue
      if (d >= R) outsideDiff++
      else insideDiff++
    }
  }
  check('圆盘外逐像素不变（变形不外溢）', outsideDiff === 0, `盘外差异=${outsideDiff}`)
  check('圆盘内确有变化（不是空操作）', insideDiff > 0, `盘内差异=${insideDiff}`)
}

// ③ 圆心不动
{
  const cxi = Math.floor(CX), cyi = Math.floor(CY)   // 中心恰好是像素 (cxi, cyi) 的中心
  const src = blank()
  src[cyi * W + cxi] = RED
  src[cyi * W + cxi + 1] = RED
  src[cyi * W + cxi - 1] = RED
  const out = applyEyeWarp(src, W, H, CX, CY, FAR_X, CY, R, S)
  // 圆心处的采样点就是圆心本身 ⇒ 该像素应保持原值（这条能验出半像素偏移）
  check('圆心像素不动（采样点在圆心）', out[cyi * W + cxi] === RED,
    `输入=0x${src[cyi * W + cxi].toString(16)} 输出=0x${out[cyi * W + cxi].toString(16)}`)
}

// ④ 环半径向外移 ⇒ 放大；⑥ 中心放大率接近 1/(1-s)
{
  const cases = [3, 6, 10, 15, 20]     // 源环半径（均 < R）
  const rows = []
  let allOutward = true, allWithinTol = true, centerOk = true
  for (const d0 of cases) {
    const src = withRing(blank(), d0)
    const out = applyEyeWarp(src, W, H, CX, CY, FAR_X, CY, R, S)
    const measured = redMeanRadius(out)
    const expected = R * radialSourceInverse(d0 / R, S)
    rows.push(`    源半径 ${String(d0).padStart(2)} → 输出 ${measured.toFixed(2)}（理论 ${expected.toFixed(2)}）放大 ${(measured / d0).toFixed(3)} 倍`)
    if (!(measured > d0)) allOutward = false
    if (Math.abs(measured - expected) > 1.5) allWithinTol = false
  }
  console.log(rows.join('\n'))
  check('★ 环半径向外移 ⇒ 内容被放大（方向正确）', allOutward)
  check('★ 实测输出半径与理论值一致（≤1.5px）', allWithinTol)

  // 最内侧那一档应接近中心放大率 1/(1-s)
  const d0 = cases[0]
  const src = withRing(blank(), d0)
  const out = applyEyeWarp(src, W, H, CX, CY, FAR_X, CY, R, S)
  const measured = redMeanRadius(out)
  const mag = measured / d0
  const theoretical = 1 / (1 - S)
  centerOk = Math.abs(mag - theoretical) / theoretical < 0.15
  check('中心附近放大率接近 1/(1-s)', centerOk, `实测=${mag.toFixed(3)} 理论=${theoretical.toFixed(3)}`)
}

// ⑤ 圆盘内不吸进圆盘外的内容
{
  // 源图：圆盘内全黑，圆盘外全白。若采样越盘，黑色区域就会被染白。
  const src = new Array(W * H).fill(WHITE)
  for (let y = 0; y < H; y++) {
    for (let x = 0; x < W; x++) {
      const d = Math.sqrt((x + 0.5 - CX) ** 2 + (y + 0.5 - CY) ** 2)
      if (d < R - 3) src[y * W + x] = BLACK   // 留 3px 缓冲，避开插值边界
    }
  }
  const out = applyEyeWarp(src, W, H, CX, CY, FAR_X, CY, R, S)
  let pulledIn = 0
  for (let y = 0; y < H; y++) {
    for (let x = 0; x < W; x++) {
      const d = Math.sqrt((x + 0.5 - CX) ** 2 + (y + 0.5 - CY) ** 2)
      if (d >= R - 3) continue
      if (out[y * W + x] !== BLACK) pulledIn++
    }
  }
  check('★ 圆盘内不会吸进圆盘外的内容（采样不越盘）', pulledIn === 0, `被染色像素=${pulledIn}`)
}

// ⑦ 双眼独立处理：两只眼睛都发生变形，且中间区域不受影响
{
  const AX = 60, BX = 140, RR = 20
  const img = blank()
  withRingCentered(img, AX, CY, 10, RED)
  withRingCentered(img, BX, CY, 10, RED)
  const out = applyEyeWarp(img, W, H, AX, CY, BX, CY, RR, S)
  let changedA = 0, changedB = 0, changedMid = 0
  for (let y = 0; y < H; y++) {
    for (let x = 0; x < W; x++) {
      const i = y * W + x
      if (img[i] === out[i]) continue
      const mx = x + 0.5
      if (Math.abs(mx - AX) < RR) changedA++
      else if (Math.abs(mx - BX) < RR) changedB++
      else changedMid++
    }
  }
  check('双眼各自变形', changedA > 0 && changedB > 0, `左=${changedA} 右=${changedB}`)
  check('两圆盘之间不受影响', changedMid === 0, `中间差异=${changedMid}`)
}

function withRingCentered(img, cx, cy, ringR, color) {
  for (let y = 0; y < H; y++) {
    for (let x = 0; x < W; x++) {
      const d = Math.sqrt((x + 0.5 - cx) ** 2 + (y + 0.5 - cy) ** 2)
      if (Math.abs(d - ringR) <= 0.5) img[y * W + x] = color
    }
  }
  return img
}

console.log('')
console.log(`结果：通过 ${passed}，失败 ${failed}`)
if (BUGGY) {
  // ★ `--buggy` 是**阳性对照**：必须真的失败，否则说明脚本形同虚设
  if (failed === 0) {
    console.log('❌ 对照模式竟然全过 ⇒ 这个脚本抓不到"径向方向写反"，验证本身不可信')
    process.exit(1)
  }
  console.log(`（对照模式：出现 ${failed} 项失败是预期的 —— 证明脚本确实能抓到"径向方向写反"这类错误）`)
} else if (failed > 0) {
  process.exit(1)
}
