// ============================================================
// 磨皮算法等价性验证（T11 改造）
// ------------------------------------------------------------
// 目的：证明「滚动行缓冲」新实现与「整图数组」旧实现在**输出上逐像素一致**。
// 做法：把 Kotlin 两版算法逐字移植到 JS，在同一张合成图上运行并比对。
// 说明：整数运算与 Kotlin 保持一致（除法取 floor，toInt() 对正数即 floor）。
// ============================================================

// ---------- 共用工具（对应 android.graphics.Color） ----------
const alpha = p => (p >>> 24) & 0xFF
const red = p => (p >>> 16) & 0xFF
const green = p => (p >>> 8) & 0xFF
const blue = p => p & 0xFF
const argb = (a, r, g, b) => (((a << 24) | (r << 16) | (g << 8) | b) >>> 0)

const makePixel = (a, r, g, b) => argb(a, r, g, b)

// 用于对比验证：开启后模拟"未修复槽位映射 bug"的旧写法（按 0,1,2… 顺序填槽）
const BUGGY_INIT = process.argv.includes('--buggy')

// ---------- 旧实现：整图 IntArray × 2 ----------
function smoothNaive(pixels, w, h, level, region) {
  const radius = level === 1 ? 2 : level === 2 ? 4 : 0
  if (radius <= 0) return pixels.slice()

  const src = pixels.slice() // 对应 tempPixels
  const out = pixels.slice()

  const yStart = Math.max(region.top + radius, radius)
  const yEnd = Math.min(region.bottom - radius, h - radius)
  const xStart = Math.max(region.left + radius, radius)
  const xEnd = Math.min(region.right - radius, w - radius)

  const blend = level * 0.3

  for (let y = yStart; y < yEnd; y++) {
    for (let x = xStart; x < xEnd; x++) {
      let r = 0, g = 0, b = 0, count = 0
      for (let dy = -radius; dy <= radius; dy++) {
        for (let dx = -radius; dx <= radius; dx++) {
          const p = src[(y + dy) * w + (x + dx)]
          r += red(p); g += green(p); b += blue(p); count++
        }
      }
      const idx = y * w + x
      const orig = src[idx]
      const blurR = Math.floor(r / count)
      const blurG = Math.floor(g / count)
      const blurB = Math.floor(b / count)

      const finalR = Math.min(255, Math.max(0, Math.trunc(red(orig) * (1 - blend) + blurR * blend)))
      const finalG = Math.min(255, Math.max(0, Math.trunc(green(orig) * (1 - blend) + blurG * blend)))
      const finalB = Math.min(255, Math.max(0, Math.trunc(blue(orig) * (1 - blend) + blurB * blend)))

      out[idx] = argb(alpha(orig), finalR, finalG, finalB)
    }
  }
  return out
}

// ---------- 新实现：滚动行缓冲 ----------
function smoothRolling(pixels, w, h, level, region) {
  const radius = level === 1 ? 2 : level === 2 ? 4 : 0
  if (radius <= 0) return pixels.slice()

  const rowCount = 2 * radius + 1
  const startX = Math.max(region.left + radius, radius)
  const endX = Math.min(region.right - radius, w - radius)
  const startY = Math.max(region.top + radius, radius)
  const endY = Math.min(region.bottom - radius, h - radius)

  const out = pixels.slice()
  if (startX >= endX || startY >= endY) return out

  // 滚动窗口
  const window = new Int32Array(rowCount * w)
  const outRow = new Int32Array(w)

  // 载入初始窗口（槽位 = 行号 % rowCount）
  if (BUGGY_INIT) {
    // 旧写法：按 0,1,2… 顺序填槽 —— 与主循环的取址规则不一致
    for (let i = 0; i < rowCount; i++) {
      const imageRow = startY - radius + i
      for (let x = 0; x < w; x++) window[i * w + x] = pixels[imageRow * w + x]
    }
  } else {
    for (let imageRow = startY - radius; imageRow <= startY + radius; imageRow++) {
      const slot = imageRow % rowCount
      for (let x = 0; x < w; x++) window[slot * w + x] = pixels[imageRow * w + x]
    }
  }

  const tapCount = rowCount * rowCount
  const blend = level * 0.3

  for (let y = startY; y < endY; y++) {
    const origSlot = (y % rowCount) * w
    for (let x = 0; x < w; x++) outRow[x] = window[origSlot + x]

    for (let x = startX; x < endX; x++) {
      let r = 0, g = 0, b = 0
      let slot = (y - radius) % rowCount
      for (let i = 0; i < rowCount; i++) {
        let idx = slot * w + x - radius
        for (let j = 0; j < rowCount; j++) {
          const p = window[idx]
          r += red(p); g += green(p); b += blue(p)
          idx++
        }
        slot++
        if (slot === rowCount) slot = 0
      }

      const orig = window[origSlot + x]
      const blurR = Math.floor(r / tapCount)
      const blurG = Math.floor(g / tapCount)
      const blurB = Math.floor(b / tapCount)

      const finalR = Math.min(255, Math.max(0, Math.trunc(red(orig) * (1 - blend) + blurR * blend)))
      const finalG = Math.min(255, Math.max(0, Math.trunc(green(orig) * (1 - blend) + blurG * blend)))
      const finalB = Math.min(255, Math.max(0, Math.trunc(blue(orig) * (1 - blend) + blurB * blend)))

      outRow[x] = argb(alpha(orig), finalR, finalG, finalB)
    }

    for (let x = 0; x < w; x++) out[y * w + x] = outRow[x]

    const nextRow = y + radius + 1
    if (nextRow < h) {
      const slot = nextRow % rowCount
      for (let x = 0; x < w; x++) window[slot * w + x] = pixels[nextRow * w + x]
    }
  }
  return out
}

// ---------- 构造测试图 ----------
function makeImage(w, h, seed) {
  const px = new Int32Array(w * h)
  let s = seed
  const rnd = () => (s = (s * 1103515245 + 12345) & 0x7fffffff) / 0x7fffffff
  for (let i = 0; i < px.length; i++) {
    px[i] = makePixel(
      255,
      Math.floor(rnd() * 256),
      Math.floor(rnd() * 256),
      Math.floor(rnd() * 256)
    )
  }
  return px
}

// ---------- 比对 ----------
let pass = 0, fail = 0
const cases = []

// 用例1：小图 + 半径2 + 全图
cases.push({ name: '20x12 r=2 全图', w: 20, h: 12, level: 1, region: { left: 0, top: 0, right: 20, bottom: 12 }, seed: 1 })
// 用例2：小图 + 半径4 + 全图
cases.push({ name: '24x16 r=4 全图', w: 24, h: 16, level: 2, region: { left: 0, top: 0, right: 24, bottom: 16 }, seed: 7 })
// 用例3：半径4 + 内嵌人脸区域（右/下边界不贴边，考验 -radius 收缩）
cases.push({ name: '30x20 r=4 内嵌区域', w: 30, h: 20, level: 2, region: { left: 5, top: 3, right: 25, bottom: 17 }, seed: 13 })
// 用例4：区域起点为 0（考验 max(region+r, r) 分支）
cases.push({ name: '30x20 r=2 区域从0开始', w: 30, h: 20, level: 1, region: { left: 0, top: 0, right: 20, bottom: 15 }, seed: 29 })
// 用例5：奇数尺寸 + 半径4（考验非整除的槽位回绕）
cases.push({ name: '33x21 r=4 全图(奇数)', w: 33, h: 21, level: 2, region: { left: 0, top: 0, right: 33, bottom: 21 }, seed: 41 })
// 用例6：区域过小（应两者都原样返回）
cases.push({ name: '20x12 r=4 区域过小', w: 20, h: 12, level: 2, region: { left: 8, top: 4, right: 12, bottom: 8 }, seed: 53 })

for (const c of cases) {
  const img = makeImage(c.w, c.h, c.seed)
  const a = smoothNaive(img, c.w, c.h, c.level, c.region)
  const b = smoothRolling(img, c.w, c.h, c.level, c.region)

  let diff = -1
  for (let i = 0; i < a.length; i++) {
    if (a[i] !== b[i]) { diff = i; break }
  }
  if (diff === -1) {
    pass++
    console.log(`  ✅ ${c.name}：逐像素一致（共 ${a.length} 像素）`)
  } else {
    fail++
    const y = Math.floor(diff / c.w), x = diff % c.w
    console.log(`  ❌ ${c.name}：第 ${diff} 个像素不一致 (x=${x}, y=${y})`)
    console.log(`       旧=${a[diff] >>> 0} 新=${b[diff] >>> 0}`)
  }
}

console.log('')
console.log(`结果：${pass} 通过 / ${fail} 失败`)

// ---------- 内存对比 ----------
const W = 4000, H = 3000
console.log('')
console.log('内存占用对比（4000x3000）：')
console.log(`  旧实现 整图 IntArray ×2 = ${(W * H * 4 * 2 / 1024 / 1024).toFixed(0)} MB`)
for (const r of [2, 4]) {
  const rc = 2 * r + 1
  console.log(`  新实现 r=${r} 滚动窗口 ${rc} 行 + 1 行输出 = ${((rc + 1) * W * 4 / 1024).toFixed(0)} KB`)
}

process.exit(fail === 0 ? 0 : 1)
