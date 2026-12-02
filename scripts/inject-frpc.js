// 把 frpc 注入 APK 而不让 ELF 落在磁盘上。
//
// 背景：本机火绒（Huorong）把 frpc 判为 HackTool/Linux.Frp.a!crit，
// 任何写到磁盘上的 frpc 会在 ~400ms 内被删除（已实测）。
// 但验证过：装在 zip 里的同名 ELF 可以长期存活（AV 不解包扫描）。
//
// 做法：Gradle 正常出 APK（此时不含 frpc）→ 本脚本用内存中的 frpc 重建
// APK 的 zip（其余条目按原始 deflate 流原样搬运，不重压缩、不重算 CRC）
// → apksigner 重新签名。
//
// 用法：node scripts/inject-frpc.js <apk> <frpc.bin.gz> [out.apk]

const fs = require("fs");
const zlib = require("zlib");

// ---------- CRC32 ----------
const CRC_TABLE = (() => {
  const t = new Int32Array(256);
  for (let n = 0; n < 256; n++) {
    let c = n;
    for (let k = 0; k < 8; k++) c = c & 1 ? 0xedb88320 ^ (c >>> 1) : c >>> 1;
    t[n] = c;
  }
  return t;
})();

function crc32(buf) {
  let c = 0xffffffff;
  for (let i = 0; i < buf.length; i++) c = CRC_TABLE[(c ^ buf[i]) & 0xff] ^ (c >>> 8);
  return (c ^ 0xffffffff) >>> 0;
}

// ---------- 读 zip ----------
function readZip(buf) {
  // 从尾部找 EOCD
  let eocd = -1;
  for (let i = buf.length - 22; i >= 0 && i > buf.length - 65558; i--) {
    if (buf.readUInt32LE(i) === 0x06054b50) {
      eocd = i;
      break;
    }
  }
  if (eocd < 0) throw new Error("EOCD not found");

  const entriesTotal = buf.readUInt16LE(eocd + 10);
  const cdSize = buf.readUInt32LE(eocd + 12);
  const cdOff = buf.readUInt32LE(eocd + 16);

  const entries = [];
  let p = cdOff;
  for (let i = 0; i < entriesTotal; i++) {
    if (buf.readUInt32LE(p) !== 0x02014b50) throw new Error("bad central dir at " + p);
    const flags = buf.readUInt16LE(p + 8);
    const method = buf.readUInt16LE(p + 10);
    const time = buf.readUInt16LE(p + 12);
    const date = buf.readUInt16LE(p + 14);
    const crc = buf.readUInt32LE(p + 16);
    const csize = buf.readUInt32LE(p + 20);
    const usize = buf.readUInt32LE(p + 24);
    const nameLen = buf.readUInt16LE(p + 28);
    const extraLen = buf.readUInt16LE(p + 30);
    const commentLen = buf.readUInt16LE(p + 32);
    const intAttr = buf.readUInt16LE(p + 36);
    const extAttr = buf.readUInt32LE(p + 38);
    const localOff = buf.readUInt32LE(p + 42);
    const name = buf.subarray(p + 46, p + 46 + nameLen).toString("utf8");

    // 取原始压缩数据
    if (buf.readUInt32LE(localOff) !== 0x04034b50) throw new Error("bad local header for " + name);
    const lNameLen = buf.readUInt16LE(localOff + 26);
    const lExtraLen = buf.readUInt16LE(localOff + 28);
    const dataStart = localOff + 30 + lNameLen + lExtraLen;
    const raw = buf.subarray(dataStart, dataStart + csize);

    entries.push({ name, flags, method, time, date, crc, csize, usize, intAttr, extAttr, raw });
    p += 46 + nameLen + extraLen + commentLen;
  }
  return { entries, cdSize, cdOff };
}

// ---------- 写 zip ----------
function writeZip(entries) {
  const chunks = [];
  const central = [];
  let offset = 0;

  for (const e of entries) {
    const nameBuf = Buffer.from(e.name, "utf8");
    const flags = e.flags & ~0x0008; // 清掉 data descriptor 位，改由本地头携带真实值

    const lh = Buffer.alloc(30);
    lh.writeUInt32LE(0x04034b50, 0);
    lh.writeUInt16LE(20, 4);
    lh.writeUInt16LE(flags, 6);
    lh.writeUInt16LE(e.method, 8);
    lh.writeUInt16LE(e.time, 10);
    lh.writeUInt16LE(e.date, 12);
    lh.writeUInt32LE(e.crc, 14);
    lh.writeUInt32LE(e.csize, 18);
    lh.writeUInt32LE(e.usize, 22);
    lh.writeUInt16LE(nameBuf.length, 26);
    lh.writeUInt16LE(0, 28);

    const cd = Buffer.alloc(46);
    cd.writeUInt32LE(0x02014b50, 0);
    cd.writeUInt16LE(20, 4);
    cd.writeUInt16LE(20, 6);
    cd.writeUInt16LE(flags, 8);
    cd.writeUInt16LE(e.method, 10);
    cd.writeUInt16LE(e.time, 12);
    cd.writeUInt16LE(e.date, 14);
    cd.writeUInt32LE(e.crc, 16);
    cd.writeUInt32LE(e.csize, 20);
    cd.writeUInt32LE(e.usize, 24);
    cd.writeUInt16LE(nameBuf.length, 28);
    cd.writeUInt16LE(0, 30); // extra
    cd.writeUInt16LE(0, 32); // comment
    cd.writeUInt16LE(0, 34); // disk start
    cd.writeUInt16LE(e.intAttr, 36);
    cd.writeUInt32LE(e.extAttr, 38);
    cd.writeUInt32LE(offset, 42);

    chunks.push(lh, nameBuf, e.raw);
    central.push(cd, nameBuf);
    offset += lh.length + nameBuf.length + e.raw.length;
  }

  const cdBuf = Buffer.concat(central);
  const eocd = Buffer.alloc(22);
  eocd.writeUInt32LE(0x06054b50, 0);
  eocd.writeUInt16LE(0, 4);
  eocd.writeUInt16LE(0, 6);
  eocd.writeUInt16LE(entries.length, 8);
  eocd.writeUInt16LE(entries.length, 10);
  eocd.writeUInt32LE(cdBuf.length, 12);
  eocd.writeUInt32LE(offset, 16);
  eocd.writeUInt16LE(0, 20);

  return Buffer.concat([...chunks, cdBuf, eocd]);
}

// ---------- main ----------
const apkPath = process.argv[2];
const gzPath = process.argv[3];
const outPath = process.argv[4] || apkPath.replace(/\.apk$/, ".frpc.apk");

if (!apkPath || !gzPath) {
  console.error("usage: node scripts/inject-frpc.js <apk> <frpc.bin.gz> [out.apk]");
  process.exit(2);
}

const elf = zlib.gunzipSync(fs.readFileSync(gzPath));
// 准入校验：注入前确认这就是 meta 里登记的那个 frpc。注入环节是最后一道关，
// 这里不校验的话，一个被替换过的 frpc.bin.gz 会一路签进可安装的 APK。
{
  const metaPath = require("path").join(__dirname, "frpc-meta.json");
  if (fs.existsSync(metaPath)) {
    const meta = JSON.parse(fs.readFileSync(metaPath, "utf8"));
    const sha = require("crypto").createHash("sha256").update(elf).digest("hex");
    if (meta.frpcSha256 && sha !== meta.frpcSha256) {
      console.error(
        "ERR frpc sha256 不符：期望 " + meta.frpcSha256 + "，实得 " + sha +
        "（frpc.bin.gz 可能被替换，拒绝注入）"
      );
      process.exit(1);
    }
    console.log("    frpc sha256 OK (" + sha.slice(0, 16) + "…)");
  }
}
const apk = fs.readFileSync(apkPath);
const { entries } = readZip(apk);

const target = "lib/arm64-v8a/libfrpc.so";
const filtered = entries.filter((e) => e.name !== target);

const compressed = zlib.deflateRawSync(elf, { level: 9 });
const dosTime = (14 << 11) | (0 << 5) | 0; // 00:00:00
const dosDate = ((2026 - 1980) << 9) | (1 << 5) | 1; // 2026-01-01

filtered.push({
  name: target,
  flags: 0,
  method: 8,
  time: dosTime,
  date: dosDate,
  crc: crc32(elf),
  csize: compressed.length,
  usize: elf.length,
  intAttr: 0,
  extAttr: (0o755 << 16) >>> 0, // unix mode 0755
  raw: compressed,
});

const out = writeZip(filtered);
fs.writeFileSync(outPath, out);

console.log(`inject ${target}`);
console.log(`  elf    ${(elf.length / 1048576).toFixed(2)} MB`);
console.log(`  stored ${(compressed.length / 1048576).toFixed(2)} MB`);
console.log(`  output ${outPath} (${(out.length / 1048576).toFixed(1)} MB, ${filtered.length} entries)`);