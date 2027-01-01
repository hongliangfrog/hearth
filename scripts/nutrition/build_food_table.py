#!/usr/bin/env python3
"""把《中国食物成分表标准版（第 6 版）》社区整理数据转成 App 里的只读食物表。

数据来源：https://github.com/Sanotsu/china-food-composition-data
  json_data_v3_20260825_qwen38max_kimi_k3_fixed/merged_*.json（1677 种食物）
  json_gi_of_foods/glycemic_index_of_foods.json（升糖指数）
版权归原书，只自用，不对外分发（docs/AGENT_TEAM_DESIGN.md 第 11 节决定 3）。

用法：
  git clone --depth 1 --filter=blob:none --sparse https://github.com/Sanotsu/china-food-composition-data /tmp/cfcd-repo
  (cd /tmp/cfcd-repo && git sparse-checkout set json_data_v3_20260825_qwen38max_kimi_k3_fixed json_gi_of_foods)
  scripts/nutrition/build_food_table.py /tmp/cfcd-repo
输出：apps/android/core/data/src/main/assets/nutrition/foods.tsv
"""
import glob, json, os, re, sys

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.normpath(os.path.join(HERE, "..", ".."))
OUT = os.path.join(ROOT, "apps/android/core/data/src/main/assets/nutrition/foods.tsv")

# 成分表分类 → 膳食宝塔的食物组（NutritionMath.GROUPS）
def group_of(cat: str) -> str:
    if cat.startswith("谷类"): return "谷薯"
    if cat.startswith("薯类淀粉"): return "谷薯"
    if cat == "蔬菜类及其制品-薯芋类": return "谷薯"
    if cat == "干豆类及其制品-大豆": return "大豆坚果"
    if cat.startswith("干豆类"): return "谷薯"  # 杂豆算进「全谷物和杂豆」
    if cat.startswith("蔬菜类") or cat.startswith("菌藻类"): return "蔬菜"
    if cat.startswith("水果类"): return "水果"
    if cat.startswith("坚果种子类"): return "大豆坚果"
    if cat.startswith("畜肉类") or cat.startswith("禽肉类"): return "畜禽肉"
    if cat.startswith("鱼虾蟹贝类"): return "水产"
    if cat.startswith("蛋类"): return "蛋"
    if cat.startswith("乳类"): return "奶"
    if cat.startswith("植物油") or cat.startswith("动物油脂"): return "油"
    return "其他"

COLS = ["energyKCal", "protein", "fat", "CHO", "dietaryFiber", "Na", "K", "Ca", "Fe", "vitaminC", "cholesterol"]

def num(v):
    if v is None: return ""
    s = str(v).strip()
    if s in ("", "—", "-", "…", "Tr", "tr", "un"): return "0" if s in ("Tr", "tr") else ""
    m = re.match(r"^\d+(\.\d+)?", s)
    return m.group(0) if m else ""

# 成分表（标准版第 6 版「一般营养成分」）里没有的调味品和常见成品（标「补」，不是表里的数）：
# 盐按氯化钠含钠 39.3% 算；其余是常见包装标签的典型值（约值），只用来估算，回答里会标「约值」
EXTRA = [
    ("X001", "食盐", "盐", "调味品（补）", "0", "0", "0", "0", "0", "39300", "", "", "", "", ""),
    ("X002", "白砂糖", "糖", "调味品（补）", "400", "0", "0", "99.9", "0", "", "", "", "", "", ""),
    ("X003", "酱油", "盐", "调味品（补，约值）", "63", "5.6", "0.1", "10.1", "0.2", "5757", "", "", "", "", ""),
    ("X101", "面包", "谷薯", "常见成品（补，约值）", "266", "7.6", "3.3", "50.6", "2.4", "490", "", "", "", "", ""),
    ("X102", "全麦面包", "谷薯", "常见成品（补，约值）", "252", "12.4", "3.5", "43.1", "6.0", "450", "", "", "", "", ""),
    ("X103", "包子", "谷薯", "常见成品（补，约值，猪肉馅）", "227", "8.7", "9.0", "28.0", "1.0", "380", "", "", "", "", ""),
    ("X104", "饺子", "谷薯", "常见成品（补，约值，猪肉白菜馅、煮熟）", "200", "8.0", "8.0", "24.0", "1.2", "420", "", "", "", "", ""),
    ("X105", "方便面", "谷薯", "常见成品（补，约值，含调料包）", "470", "9.5", "21.0", "61.0", "2.0", "1800", "", "", "", "", ""),
    ("X106", "饼干", "谷薯", "常见成品（补，约值）", "435", "9.0", "13.0", "71.0", "2.0", "300", "", "", "", "", ""),
    ("X107", "蛋糕", "其他", "常见成品（补，约值，奶油蛋糕）", "350", "6.0", "15.0", "50.0", "0.5", "220", "", "", "", "", ""),
    ("X108", "啤酒", "其他", "饮料（补，约值，每 100 毫升）", "43", "0.5", "0", "3.6", "0", "4", "", "", "", "", ""),
    ("X109", "可乐", "其他", "饮料（补，约值，每 100 毫升）", "42", "0", "0", "10.6", "0", "4", "", "", "", "", ""),
    ("X110", "奶茶", "其他", "饮料（补，约值，每 100 毫升）", "70", "1.0", "2.5", "11.0", "0", "30", "", "", "", "", ""),
]

def main():
    src = sys.argv[1] if len(sys.argv) > 1 else "/tmp/cfcd-repo"
    rows = []
    for f in sorted(glob.glob(os.path.join(src, "json_data_v3_20260825_qwen38max_kimi_k3_fixed", "merged_*.json"))):
        cat = os.path.basename(f)[len("merged_"):-len(".json")]
        for x in json.load(open(f, encoding="utf-8")):
            name = (x.get("foodName") or "").strip()
            if not name: continue
            rows.append([x.get("foodCode", ""), name, group_of(cat), cat] + [num(x.get(c)) for c in COLS])
    gi = {}
    gpath = os.path.join(src, "json_gi_of_foods", "glycemic_index_of_foods.json")
    if os.path.exists(gpath):
        for g in json.load(open(gpath, encoding="utf-8")):
            for it in g.get("list", []):
                n = str(it.get("foodName", "")).strip()
                if n and it.get("GI") is not None: gi[n] = str(it["GI"])
    def gi_of(name):
        base = re.sub(r"[（(].*?[）)]", "", name).strip()
        return gi.get(name) or gi.get(base) or ""
    os.makedirs(os.path.dirname(OUT), exist_ok=True)
    with open(OUT, "w", encoding="utf-8") as o:
        o.write("# 中国食物成分表标准版（第6版）社区整理数据，每 100 克可食部。来源 github.com/Sanotsu/china-food-composition-data；版权归原书，仅自用。\n")
        o.write("code\tname\tgroup\tcat\tkcal\tprotein\tfat\tcho\tfiber\tna\tk\tca\tfe\tvc\tchol\tgi\n")
        for r in rows:
            o.write("\t".join(r + [gi_of(r[1])]) + "\n")
        for e in EXTRA:
            o.write("\t".join(list(e) + [""]) + "\n")
    # GI 单独一份（成分表里对不上名字的也留着，FoodTable 按名字查）
    with open(os.path.join(os.path.dirname(OUT), "gi.tsv"), "w", encoding="utf-8") as o:
        o.write("# 食物升糖指数（GI），来源同上\nname\tgi\n")
        for n, v in sorted(gi.items()): o.write(f"{n}\t{v}\n")
    print(f"foods {len(rows)} + extra {len(EXTRA)}, gi {len(gi)} -> {OUT}")

if __name__ == "__main__":
    main()
