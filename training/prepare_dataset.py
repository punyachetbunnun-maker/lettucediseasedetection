#!/usr/bin/env python3
"""
Build the LettuceGuard training dataset (YOLO detection format) from one or more source datasets.

What it does
  * Merges YOLO-format datasets (for example Roboflow exports) into one dataset.
  * Renames every source class into the 3 classes the app expects, in this exact order:
        0 other_disease   (hidden in the app: Downy mildew and any other disease)
        1 Powdery_mildew
        2 healthy
    The order matters: the app hides class 0 and shows classes 1 and 2.
  * Adds background images (no lettuce at all, empty label files) so the model learns
    to stay silent on fences, cars, soil, hands, pots, other plants, sky...
  * Splits train/val/test BY GROUP, never by single image, so the same plant (or a
    Roboflow-augmented copy of the same photo) cannot sit in both train and test.
    That is what keeps the test score honest and makes overfitting visible.

Usage (from the notebook, or any machine with Python 3.8+ and PyYAML):
    python prepare_dataset.py \
        --source /path/to/roboflow_dataset_1 \
        --source /path/to/my_own_photos \
        --background /path/to/background_images \
        --out /path/to/lettuceguard_dataset

Source layout: any folder that holds images/ and labels/ folders somewhere inside it
(Roboflow's train/images + train/labels, valid/..., test/... all work). Class names are
read from the data.yaml in the source folder.

Own photos: name files plantNN_anything.jpg (plant07_front.jpg, plant07_45deg.jpg ...)
so every photo of the same plant lands in the same split.
"""

import argparse
import random
import re
import shutil
import sys
from collections import Counter, defaultdict
from pathlib import Path

try:
    import yaml
except ImportError:  # pragma: no cover
    sys.exit("PyYAML is required: pip install pyyaml")

TARGET_NAMES = ["other_disease", "Powdery_mildew", "healthy"]
OTHER, POWDERY, HEALTHY = 0, 1, 2
BACKGROUND = "background"
IMAGE_EXTS = {".jpg", ".jpeg", ".png", ".bmp", ".webp"}
DROP = "DROP"
DISEASE_WORDS = ("downy", "mildew", "bacteria", "spot", "blight", "rot", "mosaic", "virus", "septoria",
                 "rust", "wilt", "disease", "fung", "infect", "mold", "mould", "burn", "lesion", "sick")


def guess_target(name):
    """Map a source class name to a target class name by keywords."""
    n = name.lower().replace("-", " ").replace("_", " ")
    if "powder" in n:
        return "Powdery_mildew"
    if "unhealthy" in n or "not healthy" in n:
        return "other_disease"
    if any(k in n for k in ("healthy", "health", "normal", "fresh")):
        return "healthy"
    # Every other disease (downy, bacterial, septoria, mosaic, ...) becomes the hidden class
    if any(k in n for k in DISEASE_WORDS):
        return "other_disease"
    return None  # unknown (e.g. a generic "lettuce" class): the user must decide with --map


def read_source_names(src):
    for yml in sorted(src.rglob("data.yaml")) + sorted(src.rglob("*.yaml")):
        try:
            data = yaml.safe_load(yml.read_text(encoding="utf-8"))
        except Exception:
            continue
        if isinstance(data, dict) and "names" in data:
            names = data["names"]
            if isinstance(names, dict):
                names = [names[k] for k in sorted(names, key=int)]
            return list(names)
    return None


def group_key(stem, group_regex):
    m = re.match(group_regex, stem, re.IGNORECASE)
    if m:
        return m.group(1).lower()
    # Roboflow names copies of one photo like IMG_12_jpg.rf.<hash>.jpg
    return stem.split(".rf.")[0].lower()


def to_bbox_line(parts, new_cls):
    """Convert a YOLO detection or segmentation label line to a detection line."""
    coords = [float(v) for v in parts[1:]]
    if len(coords) == 4:
        cx, cy, w, h = coords
    elif len(coords) >= 6 and len(coords) % 2 == 0:
        xs, ys = coords[0::2], coords[1::2]
        x0, x1, y0, y1 = min(xs), max(xs), min(ys), max(ys)
        cx, cy, w, h = (x0 + x1) / 2, (y0 + y1) / 2, x1 - x0, y1 - y0
    else:
        return None
    if w <= 0 or h <= 0:
        return None
    return f"{new_cls} {cx:.6f} {cy:.6f} {w:.6f} {h:.6f}"


def collect_source(src_idx, src, overrides, group_regex, warnings):
    names = read_source_names(src)
    if names is None:
        sys.exit(f"No data.yaml with 'names' found in {src}")

    mapping = {}
    unknown = []
    print(f"\nSource {src_idx}: {src}")
    for i, name in enumerate(names):
        target = overrides.get(name, guess_target(name))
        if target is None:
            unknown.append(name)
        mapping[i] = target
        print(f"   class {i:>2} '{name}' -> {target or '??? (needs --map)'}")
    if unknown:
        sys.exit("Cannot tell what these classes are: " + ", ".join(repr(u) for u in unknown) +
                 "\nAdd e.g. --map '" + unknown[0] + "=healthy' (or other_disease, Powdery_mildew, DROP) and run again.")

    items = []
    for img in sorted(src.rglob("*")):
        if img.suffix.lower() not in IMAGE_EXTS or "images" not in img.parts:
            continue
        # images/ -> labels/ at the same level
        parts = list(img.parts)
        idx = len(parts) - 1 - parts[::-1].index("images")
        parts[idx] = "labels"
        label_path = Path(*parts).with_suffix(".txt")

        lines, classes, dropped = [], [], 0
        if label_path.exists():
            for raw in label_path.read_text().splitlines():
                p = raw.split()
                if not p:
                    continue
                target = mapping.get(int(float(p[0])))
                if target is None or target == DROP:
                    dropped += 1
                    continue
                new_cls = TARGET_NAMES.index(target)
                line = to_bbox_line(p, new_cls)
                if line:
                    lines.append(line)
                    classes.append(new_cls)
        if dropped and lines:
            warnings.append(f"{img.name}: {dropped} box(es) dropped but other boxes kept "
                            f"(partly labelled image, consider removing it)")
        if not lines:
            if dropped:
                continue  # only dropped objects -> not a clean background image, skip it
            warnings.append(f"{img.name}: no labels, used as a background image")
        items.append({
            "img": img,
            "lines": lines,
            "classes": classes,
            "group": f"s{src_idx}_{group_key(img.stem, group_regex)}",
            "name": f"s{src_idx}_{img.name}",
        })
    print(f"   {len(items)} images")
    return items


def collect_background(bg_dirs):
    items = []
    for bi, d in enumerate(bg_dirs):
        for img in sorted(Path(d).rglob("*")):
            if img.suffix.lower() in IMAGE_EXTS:
                items.append({
                    "img": img, "lines": [], "classes": [],
                    "group": f"bg{bi}_{img.stem.split('.rf.')[0].lower()}",
                    "name": f"bg{bi}_{img.name}",
                })
    return items


def primary_class(group_items):
    counts = Counter(c for it in group_items for c in it["classes"])
    if not counts:
        return BACKGROUND
    # Rarest classes first so small classes still reach val/test
    for cls in (OTHER, POWDERY, HEALTHY):
        if counts.get(cls):
            return cls
    return BACKGROUND


def split_groups(items, val_frac, test_frac, seed):
    groups = defaultdict(list)
    for it in items:
        groups[it["group"]].append(it)

    by_class = defaultdict(list)
    for g, its in groups.items():
        by_class[primary_class(its)].append(g)

    rng = random.Random(seed)
    assignment = {}
    for cls, gs in by_class.items():
        gs.sort()
        rng.shuffle(gs)
        n = len(gs)
        n_test = max(1, round(n * test_frac)) if n >= 3 else 0
        n_val = max(1, round(n * val_frac)) if n >= 3 else 0
        for i, g in enumerate(gs):
            assignment[g] = "test" if i < n_test else "val" if i < n_test + n_val else "train"
    return assignment


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--source", action="append", default=[], help="YOLO-format dataset folder (repeatable)")
    ap.add_argument("--background", action="append", default=[], help="folder of images with NO lettuce (repeatable)")
    ap.add_argument("--out", required=True, help="output dataset folder (will be replaced)")
    ap.add_argument("--map", action="append", default=[],
                    help="override a class mapping, e.g. --map 'Lettuce leaf=DROP' or --map 'Leaf Spot=other_disease'")
    ap.add_argument("--val", type=float, default=0.2)
    ap.add_argument("--test", type=float, default=0.1)
    ap.add_argument("--seed", type=int, default=0)
    ap.add_argument("--group-regex", default=r"^(plant\d+)",
                    help="regex whose first group names the plant in your own file names")
    args = ap.parse_args()

    if not args.source:
        sys.exit("Give at least one --source")

    overrides = {}
    for m in args.map:
        if "=" not in m:
            sys.exit(f"Bad --map '{m}', use 'Source name=target'")
        k, v = m.rsplit("=", 1)
        if v not in TARGET_NAMES + [DROP]:
            sys.exit(f"--map target must be one of {TARGET_NAMES + [DROP]}")
        overrides[k.strip()] = v.strip()

    warnings = []
    items = []
    for i, s in enumerate(args.source):
        items += collect_source(i, Path(s), overrides, args.group_regex, warnings)
    bg_items = collect_background(args.background)
    print(f"\nBackground images: {len(bg_items)}")
    items += bg_items

    assignment = split_groups(items, args.val, args.test, args.seed)

    out = Path(args.out)
    if out.exists():
        shutil.rmtree(out)
    for split in ("train", "val", "test"):
        (out / "images" / split).mkdir(parents=True)
        (out / "labels" / split).mkdir(parents=True)

    stats = {s: Counter() for s in ("train", "val", "test")}
    images = Counter()
    bg = Counter()
    for it in items:
        split = assignment[it["group"]]
        shutil.copy2(it["img"], out / "images" / split / it["name"])
        (out / "labels" / split / Path(it["name"]).with_suffix(".txt")).write_text(
            "\n".join(it["lines"]) + ("\n" if it["lines"] else ""))
        images[split] += 1
        if not it["lines"]:
            bg[split] += 1
        for c in it["classes"]:
            stats[split][TARGET_NAMES[c]] += 1

    (out / "data.yaml").write_text(yaml.safe_dump({
        "path": str(out.resolve()),
        "train": "images/train",
        "val": "images/val",
        "test": "images/test",
        "names": {i: n for i, n in enumerate(TARGET_NAMES)},
    }, sort_keys=False, allow_unicode=True))

    print("\nSplit summary (boxes per class, images, background images)")
    print(f"{'split':<6} {'other_disease':>13} {'Powdery':>8} {'healthy':>8} {'images':>7} {'backgr.':>8}")
    for s in ("train", "val", "test"):
        pct = 100 * bg[s] / images[s] if images[s] else 0
        print(f"{s:<6} {stats[s]['other_disease']:>13} {stats[s]['Powdery_mildew']:>8} "
              f"{stats[s]['healthy']:>8} {images[s]:>7} {bg[s]:>5} ({pct:.0f}%)")

    train_bg_pct = 100 * bg["train"] / images["train"] if images["train"] else 0
    if train_bg_pct < 3:
        print("\nWARNING: under 3% background images in train. Add photos of non-lettuce things "
              "(fence, car, soil, hands, pots, other plants) to cut false positives.")
    elif train_bg_pct > 15:
        print("\nWARNING: over 15% background images in train. Ultralytics suggests about 0-10%; "
              "too many can make the model miss real lettuce.")
    for cls in TARGET_NAMES:
        if stats["test"][cls] == 0:
            print(f"WARNING: no '{cls}' boxes in the test split. Add more images of it.")
    if warnings:
        print(f"\n{len(warnings)} note(s):")
        for w in warnings[:30]:
            print("   " + w)
        if len(warnings) > 30:
            print(f"   ... and {len(warnings) - 30} more")
    print(f"\nDone: {out / 'data.yaml'}")


if __name__ == "__main__":
    main()
