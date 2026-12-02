#!/usr/bin/env bash
# 真机 UI 辅助：dump 一次、按文本找坐标、点击、截屏。
# 用法：scripts/ui.sh dump|tap <text>|tapxy x y|shot <name>|texts
set -u
ADB="/c/Program Files (x86)/Android/android-sdk/platform-tools/adb"
OUT=".bootstrap/ui.xml"
mkdir -p .bootstrap
dump() { "$ADB" shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1; "$ADB" pull /sdcard/ui.xml "$OUT" >/dev/null 2>&1; }
case "${1:-dump}" in
  dump) dump; echo "dumped" ;;
  texts) dump; node -e '
    const s=require("fs").readFileSync(".bootstrap/ui.xml","utf8");
    for(const m of s.matchAll(/<node[^>]*text="([^"]*)"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"/g))
      if(m[1].trim()) console.log(m[1]+" @("+Math.round((+m[2]+ +m[4])/2)+","+Math.round((+m[3]+ +m[5])/2)+")");
  ' ;;
  tap) dump; node -e '
    const want=process.argv[1];
    const s=require("fs").readFileSync(".bootstrap/ui.xml","utf8");
    for(const m of s.matchAll(/<node[^>]*text="([^"]*)"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"/g)){
      if(m[1].trim()===want){console.log(Math.round((+m[2]+ +m[4])/2)+" "+Math.round((+m[3]+ +m[5])/2));process.exit(0)}
    }
    console.error("not found: "+want);process.exit(1)' "$2" > .bootstrap/tap.xy && {
      read -r X Y < .bootstrap/tap.xy; "$ADB" shell input tap "$X" "$Y"; echo "tapped $2 @($X,$Y)"; }
    ;;
  tapxy) "$ADB" shell input tap "$2" "$3"; echo "tapped ($2,$3)" ;;
  shot) "$ADB" exec-out screencap -p > ".bootstrap/$2.png"; echo ".bootstrap/$2.png" ;;
  *) echo "usage: ui.sh dump|texts|tap <text>|tapxy x y|shot <name>"; exit 2 ;;
esac
