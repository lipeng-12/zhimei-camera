#!/usr/bin/env node
/**
 * SettingsStore 契约对称性检查（M1-06）
 *
 * ## 为什么需要这个脚本
 * DataStore 的键是**字符串**。如果"读用的键"和"写用的键"不是同一个，
 * 症状会是「设置确实写进去了，但重启后读不出来 / 永远读到默认值」——
 * 而**编译器完全不会报错**，测试覆盖率不足时几乎无法发现。
 *
 * 本脚本直接解析 `SettingsStore.kt` 源码，检查四处契约的对称性：
 *
 *   ① [对称] `Settings` 的每个字段，必须在 `toSettings()`（读）与 `writeFrom()`（写）里**各出现一次**
 *      —— 防止"加了字段但忘了序列化"，那会导致该设置重启后丢失
 *   ② [覆盖] 每个 `KEY_*` 常量都必须被读取和写入**各用到一次**
 *   ③ [唯一] 键名字符串两两不同 —— 防止两个字段共用同一个键（互相覆盖）
 *   ④ [命名] 键名符合小写下划线规范
 *
 * ## 用法
 *   node tools/verify-settings-keys.js            # 应输出 全部通过
 *   node tools/verify-settings-keys.js --buggy    # 对照：注入错误，验证本脚本抓得出
 */

const fs = require('fs')
const path = require('path')

const BUGGY = process.argv.includes('--buggy')

const SRC = path.join(
  __dirname,
  '..',
  'app',
  'src',
  'main',
  'java',
  'com',
  'zhimei',
  'camera',
  'settings',
  'SettingsStore.kt'
)

let passed = 0
let failed = 0

function ok(name, detail = '') {
  passed++
  console.log(`  ✅ ${name}${detail ? '（' + detail + '）' : ''}`)
}

function bad(name, detail = '') {
  failed++
  console.log(`  ❌ ${name}${detail ? '（' + detail + '）' : ''}`)
}

if (!fs.existsSync(SRC)) {
  console.error(`找不到源文件：${SRC}`)
  process.exit(2)
}

let source = fs.readFileSync(SRC, 'utf8')

// --buggy：把写入用的键换成另一个（模拟"读写键不一致"这个经典错误）
if (BUGGY) {
  source = source.replace(
    'this[KEY_TIMER_SECONDS] = settings.timerSeconds',
    'this[KEY_BEAUTY_ENABLED] = settings.timerSeconds'
  )
}

console.log('')
console.log('=========== SettingsStore 契约对称性检查 ===========')
console.log(BUGGY ? '模式：★ --buggy（故意让"读写的键不一致"，验证脚本抓得出）' : '模式：正常')
console.log('')

// ============ 1) 提取 Settings 的字段 ============

const dataClassMatch = source.match(/data class Settings\s*\(([\s\S]*?)\n\)/)
if (!dataClassMatch) {
  console.error('❌ 未能解析 data class Settings，请检查源码结构是否变化')
  process.exit(2)
}

const fields = [...dataClassMatch[1].matchAll(/^\s*val\s+(\w+)\s*:/gm)].map((m) => m[1])

console.log(`【1】Settings 字段：${fields.join(', ')}`)

if (fields.length === 0) {
  bad('解析到 0 个字段')
} else {
  ok(`解析到 ${fields.length} 个字段`)
}

// ============ 2) 提取 KEY_* 常量 ============

const keyDefs = [...source.matchAll(/private val (KEY_\w+)\s*=\s*(\w+)PreferencesKey\("([^"]+)"\)/g)].map(
  (m) => ({ constName: m[1], type: m[2], keyName: m[3] })
)

console.log('')
console.log(`【2】键定义（${keyDefs.length} 个）`)
for (const k of keyDefs) {
  console.log(`    ${k.constName.padEnd(26)} → "${k.keyName}"  (${k.type})`)
}

// 注意大小写：实际调用形如 booleanPreferencesKey / stringPreferencesKey / intPreferencesKey
const nonDefaultKeys = source.match(/[A-Za-z]*PreferencesKey\("([^"]+)"\)/g) || []
if (nonDefaultKeys.length === keyDefs.length) {
  ok('所有键都由 KEY_* 常量定义（没有裸写字符串的键）')
} else {
  bad(
    '存在未通过 KEY_* 常量定义的键',
    `常量 ${keyDefs.length} 个，但源码里出现 ${nonDefaultKeys.length} 处 preferencesKey(...)`
  )
}

// ============ 3) 键名唯一性 ============

console.log('')
console.log('【3】键名唯一性')
const names = keyDefs.map((k) => k.keyName)
const dup = names.filter((n, i) => names.indexOf(n) !== i)
if (dup.length === 0) {
  ok('键名字符串两两不同', names.join(', '))
} else {
  bad('存在重复键名', dup.join(', '))
}

// ============ 4) 键名命名规范 ============

console.log('')
console.log('【4】键名命名规范（小写下划线）')
const badNames = names.filter((n) => !/^[a-z][a-z0-9_]*$/.test(n))
if (badNames.length === 0) {
  ok('全部符合小写下划线规范')
} else {
  bad('不符合规范', badNames.join(', '))
}

// ============ 5) 读取（toSettings）与写入（writeFrom）的对称性 ============

// toSettings 是表达式函数（以 `)` 收尾），writeFrom 是块函数（以 `}` 收尾），分别匹配
const readBlock = source.match(/private fun Preferences\.toSettings\(\)[\s\S]*?\n    \)/)
const writeBlock = source.match(/private fun MutablePreferences\.writeFrom\([\s\S]*?\n    \}/)

console.log('')
console.log('【5】读写对称性（每个字段在 toSettings 与 writeFrom 中各出现一次）')

if (!readBlock || !writeBlock) {
  bad('未能解析 toSettings / writeFrom 函数体')
} else {
  const readKeys = [...readBlock[0].matchAll(/this\[(KEY_\w+)\]/g)].map((m) => m[1])
  const writeKeys = [...writeBlock[0].matchAll(/this\[(KEY_\w+)\]\s*=/g)].map((m) => m[1])

  // 每个 KEY_* 常量都该被读一次、写一次
  for (const k of keyDefs) {
    const r = readKeys.filter((x) => x === k.constName).length
    const w = writeKeys.filter((x) => x === k.constName).length
    if (r === 1 && w === 1) {
      ok(`${k.constName} 读 1 次 / 写 1 次`)
    } else {
      bad(`${k.constName} 读写次数异常`, `读 ${r} 次、写 ${w} 次（期望各 1 次）`)
    }
  }

  // 被读/写的键，必须都有定义（防止写了一个不存在的常量名）
  const defined = new Set(keyDefs.map((k) => k.constName))
  const orphans = [...new Set([...readKeys, ...writeKeys])].filter((x) => !defined.has(x))
  if (orphans.length === 0) {
    ok('读写的键均有定义')
  } else {
    bad('读写中出现了未定义的键', orphans.join(', '))
  }
}

// ============ 6) 字段数 vs 键数 ============

console.log('')
console.log('【6】字段数与键数一致')
if (fields.length === keyDefs.length) {
  ok(`${fields.length} 个字段 ↔ ${keyDefs.length} 个键`)
} else {
  bad(
    '字段数与键数不匹配',
    `字段 ${fields.length} 个、键 ${keyDefs.length} 个 —— 可能加了字段但忘了加键（该设置将无法持久化）`
  )
}

// ============ 结果 ============

console.log('')
console.log('=========== 结果 ===========')
console.log(`  通过 ${passed} 项，失败 ${failed} 项`)
console.log('')

if (BUGGY) {
  if (failed > 0) {
    console.log('（--buggy 模式下有失败是**预期**的：说明本脚本确实抓得出"读写键不一致"）')
  } else {
    console.log('⚠ 异常：--buggy 模式本应失败却全部通过 —— 断言不够敏感，需加强')
  }
} else if (failed === 0) {
  console.log('✓ 全部通过：设置项的读写契约对称')
} else {
  console.log('✗ 存在失败项，设置持久化可能不完整，请勿提交')
}
console.log('')

process.exit(BUGGY ? (failed > 0 ? 0 : 1) : failed === 0 ? 0 : 1)
