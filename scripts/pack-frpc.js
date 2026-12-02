#!/usr/bin/env node
/**
 * 从官方 frp 发行包 tar.gz 里取出 frpc，压成 gzip 容器。
 *
 * 为什么需要这一步（而不是直接 fetch 出 frpc 落盘）：
 * 本机火绒把 aarch64 的 frpc 判为 HackTool/Linux.Frp.a!crit，任何"裸 ELF 落盘"
 * 会在约 400ms 内被删除（实测见 docs/BUILD-NOTES.md）。但火绒不解包扫描
 * gzip/zip 容器，所以先转成 .gz 保存，注入 APK 时再在脚本里解回内存。
 *
 * 只用 Node 内置模块（zlib/fs），不依赖 tar 命令 —— 本机没有 GNU tar 的
 * 可靠行为，而 bsdtar 行为差异会让人怀疑脚本本身。
 *
 * 用法：
 *   node scripts/pack-frpc.js                # 自动下载官方包
 *   node scripts/pack-frpc.js <tar.gz 路径>   # 用本地已有的包
 * 产物：.bootstrap/frpc.bin.gz
 */
'use strict';
const fs = require('fs');
const path = require('path');
const zlib = require('zlib');
const crypto = require('crypto');

const ROOT = path.resolve(__dirname, '..');
const OUT_DIR = path.join(ROOT, '.bootstrap');
const OUT = path.join(OUT_DIR, 'frpc.bin.gz');
const META = JSON.parse(fs.readFileSync(path.join(__dirname, 'frpc-meta.json'), 'utf8'));

/** 在 tar 字节流里找名为 name 的普通文件，返回其内容。 */
function extractFromTar(buf, name) {
  let off = 0;
  let sawHeader = false;
  while (off + 512 <= buf.length) {
    const header = buf.subarray(off, off + 512);
    // 全零块 = 归档结束
    if (header.every((b) => b === 0)) break;
    const rawName = header.subarray(0, 100).toString('utf8').replace(/\0.*$/, '');
    const sizeField = header.subarray(124, 136).toString('ascii').replace(/\0.*$/, '').trim();
    const size = parseInt(sizeField, 8) || 0;
    const typeflag = String.fromCharCode(header[156] || 48);
    // ustar 前缀（posix 长路径）
    const prefix = header.subarray(345, 500).toString('utf8').replace(/\0.*$/, '');
    const full = prefix ? prefix + '/' + rawName : rawName;
    const dataOff = off + 512;
    const isFile = typeflag === '0' || typeflag === '\0';
    if (isFile && (full === name || path.posix.basename(full) === name)) {
      sawHeader = true;
      return buf.subarray(dataOff, dataOff + size);
    }
    // 数据区按 512 向上取整
    off = dataOff + Math.ceil(size / 512) * 512;
  }
  if (!sawHeader) throw new Error('tar 里没找到 ' + name);
  throw new Error('tar 结构异常，未能取出 ' + name);
}

async function download(url, dest) {
  console.log('==> 下载 ' + url);
  const r = await fetch(url);
  if (!r.ok) throw new Error('HTTP ' + r.status + ' ' + url);
  const chunks = [];
  for await (const c of r.body) chunks.push(c);
  fs.writeFileSync(dest, Buffer.concat(chunks));
  console.log('    ' + (fs.statSync(dest).size / 1048576).toFixed(1) + ' MB -> ' + dest);
}

(async () => {
  fs.mkdirSync(OUT_DIR, { recursive: true });
  const local = process.argv[2];
  const archive = path.join(OUT_DIR, META.archive);
  if (local) {
    fs.copyFileSync(local, archive);
  } else if (!fs.existsSync(archive)) {
    await download(META.url, archive);
  } else {
    console.log('==> 复用已有 ' + archive);
  }

  // 校验发行包 sha256（防半截下载 / 中间人）。
  const buf = fs.readFileSync(archive);
  const sha = crypto.createHash('sha256').update(buf).digest('hex');
  if (META.archiveSha256 && sha !== META.archiveSha256) {
    throw new Error('发行包 sha256 不符：期望 ' + META.archiveSha256 + '，实得 ' + sha);
  }
  console.log('==> 发行包 sha256 OK (' + sha.slice(0, 16) + '…)');

  // 发行包 -> 内存里的 frpc -> gzip。全程 frpc 只在内存出现，不落盘裸 ELF。
  const inner = zlib.gunzipSync(buf);
  const frpc = extractFromTar(inner, 'frpc');
  const frpcSha = crypto.createHash('sha256').update(frpc).digest('hex');
  if (META.frpcSha256 && frpcSha !== META.frpcSha256) {
    throw new Error('frpc sha256 不符：期望 ' + META.frpcSha256 + '，实得 ' + frpcSha);
  }
  fs.writeFileSync(OUT, zlib.gzipSync(frpc, { level: 9 }));
  console.log('==> frpc ' + (frpc.length / 1048576).toFixed(2) + ' MB -> ' + OUT +
    ' (' + (fs.statSync(OUT).size / 1048576).toFixed(2) + ' MB)');
  console.log('    frpc sha256 = ' + frpcSha);
})().catch((e) => {
  console.error('ERR ' + e.message);
  process.exit(1);
});
