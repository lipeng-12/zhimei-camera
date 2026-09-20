#!/usr/bin/env node
/**
 * inspect-tflite.js —— 解析 TFLite 模型的输入/输出张量形状与类型（不依赖 Android/真机）。
 *
 * 为什么需要：接入新模型前必须知道它的输入尺寸/通道/数值域、输出形状，
 * 否则预处理会静默出错。之前只能靠 App 启动日志（需要真机/模拟器），
 * 这个脚本直接解析 .tflite 的 flatbuffer 元数据，纯 Node 即可跑。
 *
 * 用法：
 *   node tools/inspect-tflite.js                     # 检查 assets/models 下全部模型
 *   node tools/inspect-tflite.js <路径.tflite> ...    # 检查指定模型
 *
 * 输出示例：
 *   selfie_segmenter.tflite  输入[0]=FLOAT32 [1,256,256,3]  输出[249]=FLOAT32 [1,256,256,1]
 *
 * 原理：TFLite 文件是 FlatBuffer，头部 4 字节是 root table 偏移、随后 4 字节魔数 TFL3。
 * 递归读 Model.subgraphs[0].tensors 里每个张量的 shape/type，再按 inputs/outputs 标出。
 */

'use strict';

const fs = require('fs');
const path = require('path');

const TENSOR_TYPE = {
  0: 'FLOAT32', 1: 'FLOAT16', 2: 'INT32', 3: 'UINT8', 4: 'INT64',
  5: 'STRING', 6: 'BOOL', 7: 'INT16', 8: 'COMPLEX64', 9: 'INT8', 10: 'FLOAT64',
};

class Reader {
  constructor(buf) { this.buf = buf; }
  u32(off) { return this.buf.readUInt32LE(off); }
  i32(off) { return this.buf.readInt32LE(off); }
  u16(off) { return this.buf.readUInt16LE(off); }
  u8(off) { return this.buf.readUInt8(off); }

  /** 读 table 的某个字段（返回字段数据位置，字段不存在返回 null） */
  field(tablePos, idx) {
    const soff = this.i32(tablePos);
    const vt = tablePos - soff;
    const vtSize = this.u16(vt);
    if (idx * 2 + 4 >= vtSize) return null;
    const off = this.u16(vt + 4 + idx * 2);
    return off === 0 ? null : tablePos + off;
  }

  /** 读 vector 字段（返回 {start, len}，start 指向元素数组起点） */
  vector(fieldPos) {
    const v = fieldPos + this.u32(fieldPos);
    return { start: v + 4, len: this.u32(v), at: v };
  }

  /** 读 vector of tables 的第 i 个 table 的起始位置 */
  tableAt(vecStart, i) {
    const elem = vecStart + i * 4;
    return elem + this.u32(elem);
  }
}

function inspectModel(file) {
  const buf = fs.readFileSync(file);
  if (buf.toString('latin1', 4, 8) !== 'TFL3') {
    return { file, error: '不是 TFLite 文件（魔数非 TFL3）' };
  }
  const r = new Reader(buf);
  const root = r.u32(0);

  // Model.subgraphs 字段号 = 2
  const sgField = r.field(root, 2);
  if (sgField == null) return { file, error: '找不到 subgraphs' };
  const sgVec = r.vector(sgField);
  if (sgVec.len < 1) return { file, error: 'subgraphs 为空' };
  const sg0 = r.tableAt(sgVec.start, 0);

  // SubGraph: tensors=0, inputs=1, outputs=2
  const tensorsF = r.field(sg0, 0);
  const inputsF = r.field(sg0, 1);
  const outputsF = r.field(sg0, 2);
  if (tensorsF == null || inputsF == null || outputsF == null) {
    return { file, error: '找不到 tensors/inputs/outputs' };
  }
  const tVec = r.vector(tensorsF);
  const inVec = r.vector(inputsF);
  const outVec = r.vector(outputsF);
  const inIds = new Set();
  for (let i = 0; i < inVec.len; i++) inIds.add(r.i32(inVec.start + i * 4));
  const outIds = new Set();
  for (let i = 0; i < outVec.len; i++) outIds.add(r.i32(outVec.start + i * 4));

  const tensors = [];
  for (let i = 0; i < tVec.len; i++) {
    const tp = r.tableAt(tVec.start, i);
    const shapeF = r.field(tp, 0); // Tensor.shape = 0
    const typeF = r.field(tp, 1);  // Tensor.type = 1
    let shape = null;
    if (shapeF != null) {
      const sv = r.vector(shapeF);
      shape = [];
      for (let j = 0; j < sv.len; j++) shape.push(r.i32(sv.start + j * 4));
    }
    const type = typeF != null ? (TENSOR_TYPE[r.u8(typeF)] || '?') : 'FLOAT32'; // 字段缺省 = FLOAT32（TensorType 默认值 0，flatbuffer 不写）
    tensors.push({ id: i, type, shape });
  }

  const inputs = [...inIds].map((id) => tensors[id]);
  const outputs = [...outIds].map((id) => tensors[id]);
  return { file, inputs, outputs };
}

function fmt(t) {
  return `${t.type} [${(t.shape || []).join(',')}]`;
}

function main() {
  const args = process.argv.slice(2);
  let files;
  if (args.length > 0) {
    files = args;
  } else {
    const dir = path.join(__dirname, '..', 'app', 'src', 'main', 'assets', 'models');
    if (!fs.existsSync(dir)) {
      console.error('未找到 assets/models 目录，请手动传入模型路径');
      process.exit(1);
    }
    files = fs.readdirSync(dir).filter((f) => f.endsWith('.tflite')).map((f) => path.join(dir, f));
  }
  if (files.length === 0) {
    console.error('没有要检查的模型');
    process.exit(1);
  }

  for (const f of files) {
    const r = inspectModel(f);
    const name = path.basename(f);
    if (r.error) {
      console.log(`${name}  ❌ ${r.error}`);
      continue;
    }
    const ins = r.inputs.map(fmt).join('，');
    const outs = r.outputs.map(fmt).join('，');
    console.log(`${name}  输入=${ins}  输出=${outs}`);
  }
}

main();
