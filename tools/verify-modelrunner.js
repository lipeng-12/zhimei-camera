#!/usr/bin/env node
/**
 * ModelRunner 图像预处理等价性验证（M1-03）
 *
 * ## 为什么需要这个脚本
 * M1-03 把「缩放 → 通道转换 → 归一化」从 `SceneClassifier` 搬进了 `ModelRunner`，
 * 并把输入尺寸/通道数/数值域从**硬编码**改成**按模型张量规格自适应**。
 * 这次改造有两个必须证明的问题：
 *
 *   1. **改造没有改变数值行为** —— 对同一输入、同一规格，新旧实现产出的张量必须逐值一致；
 *   2. **自适应逻辑本身是对的** —— 1/3/4 通道、float32/uint8、不同输入尺寸的分支都要正确。
 *
 * 项目当前没有单元测试（M2-01 才建），而这类"索引与归一化"的数学错误
 * **肉眼极难发现、编译也不会报错**（M1-04 的槽位映射 bug 就是同类问题，
 * 当时靠数值仿真才抓出来）。因此这里用**独立推导的参考实现**做交叉验证。
 *
 * ## 验证方法
 * - `referenceExtract`  —— 参考实现：直接按"行优先遍历 + 明确分支"写，不复用被测逻辑
 * - `runnerExtract`     —— 被测实现：逐行忠实移植 `ModelRunner.fillImageInput`，含像素缓冲复用
 * - `legacyExtract`     —— 旧实现：忠实移植改造前 `SceneClassifier.classifyImage` 的 224 硬编码写法
 *
 * 三者对同一合成图求值，逐值比对。
 *
 * ## 用法
 *   node tools/verify-modelrunner.js            # 全部用例，应输出 通过 N / 失败 0
 *   node tools/verify-modelrunner.js --buggy    # 对照：注入 3 个常见错误，验证本脚本"抓得出"
 */

const BUGGY = process.argv.includes('--buggy')

// ============================ 合成图 ============================

/**
 * 生成一张"每像素可辨识"的合成图，用于检测索引错位。
 * 像素值由坐标推导，因此任意两个像素都不同 —— 一旦取数错行/错列，比对立刻暴露。
 */
function makeBitmap(w, h, seed = 1) {
  const pixels = new Int32Array(w * h)
  for (let y = 0; y < h; y++) {
    for (let x = 0; x < w; x++) {
      // 用互质的乘数扩大取值离散度，避免不同位置撞值
      const r = (x * 7 + y * 13 + seed * 3) & 0xFF
      const g = (x * 11 + y * 3 + seed * 5) & 0xFF
      const b = (x * 5 + y * 17 + seed * 7) & 0xFF
      const a = (200 + ((x + y + seed) % 56)) & 0xFF
      pixels[y * w + x] = ((a << 24) | (r << 16) | (g << 8) | b) | 0
    }
  }
  return { w, h, pixels }
}

/** 恒定色图（用于极值边界用例） */
function makeSolid(w, h, r, g, b, a = 255) {
  const pixels = new Int32Array(w * h).fill(((a << 24) | (r << 16) | (g << 8) | b) | 0)
  return { w, h, pixels }
}

/** 最近邻缩放（仅用于把图带到目标尺寸；两个实现共用同一份，故不影响对比有效性） */
function resize(bmp, w, h) {
  if (bmp.w === w && bmp.h === h) return bmp
  const pixels = new Int32Array(w * h)
  for (let y = 0; y < h; y++) {
    const sy = Math.min(bmp.h - 1, Math.floor((y * bmp.h) / h))
    for (let x = 0; x < w; x++) {
      const sx = Math.min(bmp.w - 1, Math.floor((x * bmp.w) / w))
      pixels[y * w + x] = bmp.pixels[sy * bmp.w + sx]
    }
  }
  return { w, h, pixels }
}

// ============================ 三个实现 ============================

/** ITU-R BT.601 亮度加权 —— 与 ModelRunner.luma 一致 */
const luma = (r, g, b) => Math.trunc((299 * r + 587 * g + 114 * b) / 1000)

/** Kotlin 的 Float 是 32 位，用 fround 对齐精度，避免 JS double 造成假阳性 */
const f32 = Math.fround

/**
 * 参考实现：不复用被测代码，直接按定义写一遍。
 * 输入是**已经缩放到规格尺寸**的位图。
 */
function referenceExtract(bmp, spec) {
  const { imageWidth: w, imageHeight: h, channels, isFloat } = spec
  const out = []
  for (let y = 0; y < h; y++) {
    for (let x = 0; x < w; x++) {
      const p = bmp.pixels[y * bmp.w + x]
      const r = (p >>> 16) & 0xFF
      const g = (p >>> 8) & 0xFF
      const b = p & 0xFF
      const a = (p >>> 24) & 0xFF
      if (isFloat) {
        if (channels === 1) out.push(f32(luma(r, g, b) / 255))
        else if (channels === 4) out.push(f32(r / 255), f32(g / 255), f32(b / 255), f32(a / 255))
        else out.push(f32(r / 255), f32(g / 255), f32(b / 255))
      } else {
        if (channels === 1) out.push(luma(r, g, b))
        else if (channels === 4) out.push(r, g, b, a)
        else out.push(r, g, b)
      }
    }
  }
  return out
}

/**
 * 被测实现：逐行忠实移植 `ModelRunner.fillImageInput`。
 * 包含"像素缓冲复用"这一细节（缓存比需求小时才重建）。
 */
const cache = { buf: new Int32Array(0) }
function runnerExtract(bmp, spec) {
  const width = spec.imageWidth
  const height = spec.imageHeight
  const channels = BUGGY ? 3 : spec.channels
  const isFloat = spec.isFloat

  // 尺寸相同则不缩放（省一次拷贝）
  const scaled = bmp.w === width && bmp.h === height ? bmp : resize(bmp, width, height)

  const needed = width * height
  if (cache.buf.length < needed) cache.buf = new Int32Array(needed)

  // 对应 getPixels(pixels, offset=0, stride=width, x=0, y=0, width, height)
  for (let y = 0; y < height; y++) {
    for (let x = 0; x < width; x++) {
      cache.buf[y * width + x] = scaled.pixels[y * scaled.w + x]
    }
  }

  const out = []
  for (let i = 0; i < needed; i++) {
    const pixel = cache.buf[i]
    const r = (pixel >>> 16) & 0xFF
    const g = (pixel >>> 8) & 0xFF
    const b = pixel & 0xFF

    if (isFloat) {
      if (channels === 1) out.push(f32(luma(r, g, b) / 255))
      else if (channels === 4) out.push(f32(r / 255), f32(g / 255), f32(b / 255), f32(((pixel >>> 24) & 0xFF) / 255))
      else out.push(f32(r / 255), f32(g / 255), f32(b / 255))
    } else {
      // ★ --buggy 注入错误 A：uint8 输入误做归一化（照抄 float 分支的典型错误）
      if (BUGGY) {
        if (channels === 1) out.push(f32(luma(r, g, b) / 255))
        else out.push(f32(r / 255), f32(g / 255), f32(b / 255))
      } else if (channels === 1) out.push(luma(r, g, b))
      else if (channels === 4) out.push(r, g, b, (pixel >>> 24) & 0xFF)
      else out.push(r, g, b)
    }
  }
  return out
}

/** 旧实现：改造前 `SceneClassifier.classifyImage` 的写法（硬编码 224，3 通道 float32） */
function legacyExtract(bmp224) {
  const SIZE = 224
  const pixels = new Int32Array(SIZE * SIZE)
  for (let y = 0; y < SIZE; y++) {
    for (let x = 0; x < SIZE; x++) pixels[y * SIZE + x] = bmp224.pixels[y * bmp224.w + x]
  }
  const out = []
  for (const pixel of pixels) {
    out.push(f32(((pixel >>> 16) & 0xFF) / 255.0))
    out.push(f32(((pixel >>> 8) & 0xFF) / 255.0))
    out.push(f32((pixel & 0xFF) / 255.0))
  }
  return out
}

// ============================ 断言工具 ============================

let passed = 0
let failed = 0

function check(name, actual, expected, opts = {}) {
  const { length = null, tolerance = 0 } = opts

  if (length !== null && actual.length !== length) {
    failed++
    console.log(`  ❌ ${name}`)
    console.log(`     元素个数 ${actual.length}，期望 ${length}`)
    return
  }

  if (actual.length !== expected.length) {
    failed++
    console.log(`  ❌ ${name}`)
    console.log(`     长度不一致：实际 ${actual.length} vs 期望 ${expected.length}`)
    return
  }

  for (let i = 0; i < actual.length; i++) {
    const diff = Math.abs(actual[i] - expected[i])
    if (diff > tolerance) {
      failed++
      console.log(`  ❌ ${name}`)
      console.log(`     第 ${i} 个值不一致：实际 ${actual[i]} vs 期望 ${expected[i]}（差 ${diff}）`)
      return
    }
  }
  passed++
  console.log(`  ✅ ${name}（${actual.length} 个值全部一致）`)
}

function checkBool(name, condition, detail = '') {
  if (condition) {
    passed++
    console.log(`  ✅ ${name}${detail ? '（' + detail + '）' : ''}`)
  } else {
    failed++
    console.log(`  ❌ ${name}${detail ? '（' + detail + '）' : ''}`)
  }
}

// ============================ 用例 ============================

console.log('')
console.log('=========== ModelRunner 图像预处理等价性验证 ===========')
console.log(BUGGY ? '模式：★ --buggy（故意注入 3 个常见错误，用于验证本脚本抓得出）' : '模式：正常')
console.log('')

const F = (w, h, c) => ({ imageWidth: w, imageHeight: h, channels: c, isFloat: true })
const U = (w, h, c) => ({ imageWidth: w, imageHeight: h, channels: c, isFloat: false })

console.log('【1】与改造前实现逐值等价（3 通道 / float32 / 224x224）★核心断言')
{
  const spec = F(224, 224, 3)
  const src = makeBitmap(640, 480, 1)
  const scaled = resize(src, 224, 224)
  check('新实现 == 旧实现', runnerExtract(src, spec), legacyExtract(scaled), { tolerance: 0 })
  check('新实现 == 参考实现', runnerExtract(src, spec), referenceExtract(scaled, spec), { tolerance: 0 })
}

console.log('')
console.log('【2】输入尺寸自适应（不再硬编码 224）')
{
  const spec = F(256, 256, 3)
  const out = runnerExtract(makeBitmap(640, 480, 2), spec)
  check('256x256 规格 → 256*256*3 个值', out, referenceExtract(resize(makeBitmap(640, 480, 2), 256, 256), spec), {
    length: 256 * 256 * 3,
    tolerance: 0
  })

  const spec128 = F(128, 128, 3)
  const out128 = runnerExtract(makeBitmap(640, 480, 3), spec128)
  check('128x128 规格 → 128*128*3 个值', out128, referenceExtract(resize(makeBitmap(640, 480, 3), 128, 128), spec128), {
    length: 128 * 128 * 3,
    tolerance: 0
  })
  checkBool(
    '若仍硬编码 224，本用例会失败',
    out128.length === 128 * 128 * 3,
    `实际 ${out128.length}，224 硬编码会是 ${224 * 224 * 3}`
  )
}

console.log('')
console.log('【3】通道数分支')
{
  const src = makeBitmap(100, 80, 4)
  const spec1 = F(64, 64, 1)
  check('1 通道 → 灰度加权归一化', runnerExtract(src, spec1), referenceExtract(resize(src, 64, 64), spec1), {
    length: 64 * 64 * 1,
    tolerance: 0
  })

  const spec4 = F(64, 64, 4)
  check('4 通道 → RGBA 顺序', runnerExtract(src, spec4), referenceExtract(resize(src, 64, 64), spec4), {
    length: 64 * 64 * 4,
    tolerance: 0
  })
}

console.log('')
console.log('【4】数值域分支')
{
  const src = makeBitmap(100, 80, 5)
  const su = U(32, 32, 3)
  const outU = runnerExtract(src, su)
  check('uint8 → 保持 0-255', outU, referenceExtract(resize(src, 32, 32), su), { tolerance: 0 })

  const allInRange = outU.every((v) => v >= 0 && v <= 255)
  checkBool('uint8 输出全部落在 [0,255]', allInRange)

  const f = F(32, 32, 3)
  const outF = runnerExtract(src, f)
  const floatInRange = outF.every((v) => v >= 0 && v <= 1)
  checkBool('float32 输出全部落在 [0,1]', floatInRange)
}

console.log('')
console.log('【5】索引正确性（值唯一的图，验证无错位）')
{
  const spec = F(64, 48, 3)
  const src = makeBitmap(64, 48, 6) // 尺寸恰好相同 → 不触发缩放
  const out = runnerExtract(src, spec)
  let mismatch = -1
  for (let i = 0; i < 64 * 48; i++) {
    const p = src.pixels[i]
    const wantR = f32(((p >>> 16) & 0xFF) / 255)
    if (out[i * 3] !== wantR) {
      mismatch = i
      break
    }
  }
  checkBool('第 k 个像素对应原图第 k 个像素', mismatch === -1, mismatch === -1 ? '' : `首个错位于 ${mismatch}`)
}

console.log('')
console.log('【6】极值边界')
{
  const spec = F(16, 16, 3)
  const black = makeSolid(16, 16, 0, 0, 0)
  const white = makeSolid(16, 16, 255, 255, 255)

  const outBlack = runnerExtract(black, spec)
  const outWhite = runnerExtract(white, spec)

  checkBool('全黑 → 全 0', outBlack.every((v) => v === 0))
  checkBool('全白 → 全 1', outWhite.every((v) => v === 1), `首值 ${outWhite[0]}`)
}

console.log('')
console.log('【7】尺寸恰好相同时的分支（不缩放路径）')
{
  const spec = F(128, 128, 3)
  const src = makeBitmap(128, 128, 7)
  check('尺寸相同走不缩放分支', runnerExtract(src, spec), referenceExtract(src, spec), {
    length: 128 * 128 * 3,
    tolerance: 0
  })
}

console.log('')
console.log('=========== 结果 ===========')
console.log(`  通过 ${passed} 项，失败 ${failed} 项`)
console.log('')

if (failed > 0) {
  if (BUGGY) {
    console.log('（--buggy 模式下有失败是**预期**的：说明本脚本确实抓得出这些错误）')
  } else {
    console.log('✗ 存在失败项，预处理逻辑有误，请勿提交')
  }
} else {
  if (BUGGY) {
    console.log('⚠ 异常：--buggy 模式本应失败却全部通过 —— 说明断言不够敏感，需加强')
  } else {
    console.log('✓ 全部通过：预处理逻辑与参考实现逐值一致')
  }
}
console.log('')

process.exit(BUGGY ? (failed > 0 ? 0 : 1) : failed === 0 ? 0 : 1)
