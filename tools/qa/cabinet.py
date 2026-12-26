"""Stage a block-entity replay. Use a fresh control folder in a disposable coast copy."""
from argparse import ArgumentParser
import csv
from math import isclose
from pathlib import Path

ROOM = """run gamerule doTileDrops false
run fill 1056 145 815 1074 154 834 minecraft:air
run fill 1057 145 815 1074 145 834 minecraft:spruce_planks
run fill 1069 146 816 1069 151 833 minecraft:spruce_log[axis=z]
run fill 1069 148 819 1069 150 821 minecraft:glass
run fill 1068 146 816 1068 151 816 minecraft:stripped_spruce_log
run fill 1068 146 833 1068 151 833 minecraft:stripped_spruce_log
run fill 1063 146 816 1063 151 816 minecraft:stripped_spruce_log
run fill 1063 146 833 1063 151 833 minecraft:stripped_spruce_log
run fill 1063 151 816 1069 151 833 minecraft:dark_oak_slab
run fill 1063 149 816 1063 149 833 minecraft:dark_oak_fence
run setblock 1063 148 820 minecraft:lantern[hanging=true]
run setblock 1063 148 828 minecraft:soul_lantern[hanging=true]
run setblock 1065 146 820 minecraft:chest[facing=west]
run setblock 1065 146 821 minecraft:trapped_chest[facing=west]
run setblock 1065 146 822 minecraft:ender_chest[facing=west]
run setblock 1065 146 823 minecraft:cyan_shulker_box[facing=up]
run setblock 1065 146 824 minecraft:bell[attachment=floor,facing=west]
run setblock 1065 146 825 minecraft:decorated_pot[facing=west]
run setblock 1065 146 826 minecraft:red_bed[part=foot,facing=south]
run setblock 1065 146 827 minecraft:red_bed[part=head,facing=south]
run setblock 1065 146 828 minecraft:birch_sign[rotation=4]
run setblock 1065 146 829 minecraft:blue_banner[rotation=4]
run setblock 1067 146 824 minecraft:lantern
run gamerule doTileDrops true
wait 0.4"""

MOVE = """cam 6 pos w 1061.09 147.41 826.78 look w 1065.50 146.50 824.26 fov 50
at .2 models
at .35 snapshot start 2
at 3 snapshot middle 2
at 5.30 snapshot end 2
at 5.9 models"""
LIMITS = """at 2.1 set modellimit 16
at 2.7 models
at 3.1 set modellimit 0
at 3.73 models
at 4.12 set modellimit 128
at 4.8 models"""
CHANGE = """run setblock 1065 146 821 minecraft:air
run setblock 1065 146 823 minecraft:magenta_shulker_box[facing=south]
run setblock 1065 146 824 minecraft:air
run setblock 1065 146 825 minecraft:lantern"""
CLEAR = """run gamerule doTileDrops false
run fill 1065 146 818 1065 147 831 minecraft:air
run gamerule doTileDrops true"""


WIDE = "1059.62 147.93 824.50 look w 1065.5 146.79 824.50 fov 56"


def take(name, scene="", *, traced="boats", close=False, frames=61):
    cam = ("1061.18 146.76 826.96 look w 1065.54 146.71 823.13 fov 49" if close else
           WIDE)
    events = ["at 0.35 models", "at 1.25 snapshot props 3", "at 1.77 models"]
    if name == "stores":
        events.append(LIMITS)
    if name == "reflection":
        del events[1]
    return f"""# Only use inside a disposable copy of the QA coast.
name {name}
frames {frames}
fps 24
out png
every {48 if name == 'slide' else 20}
settle {3 if name == 'sprites' else 2}
preroll {1.5 if name == 'slide' else 2}
weather clear
time {12500 if close else 2880}
run gamemode spectator
player 1060.5 147 824.5 270 6
{scene}
set denoiser 2
set dlss 2
set spectrum balanced
set bounces 5
set entities on
set blockmodels {'off' if name == 'sprites' else 'on'}
set modellimit 128
set traced {traced}
set suntilt 15
set exposure {6.4 if close else 1.3}
cam 0 pos w {cam}
{MOVE if name == 'slide' else chr(10).join(events)}
"""


def shots():
    return [take("sprites", ROOM), take("furniture"), take("slide", frames=145),
            take("reflection", traced="none"), take("close", traced="all", close=True),
            take("changed", CHANGE, traced="player", close=True), take("cleared", CLEAR),
            take("stores", "run fill 1064 146 817 1068 149 831 minecraft:magenta_shulker_box",
                 frames=121)]


def reference_shots(edits=False, active=False):
    """Isolate the meter, or explicitly allow off-screen world activity during the same takes."""
    # The rendering thread keeps running. Do not let random block ticks or
    # entities turn a stationary camera into an unintended geometry test.
    for name, spectrum, models in (("meter", "balanced", "on"), ("plain", "rgb", "off"),
                                    ("restore", "balanced", "on")):
        reference = name != "restore"
        setup = ROOM if name == "meter" else "wait .25"
        if name == "meter" and not active:
            setup += "\nrun tick freeze"
        if not reference and not active:
            setup += "\nrun tick unfreeze"
        actions = [".25 models"]
        if reference:
            if edits:
                # The room starts with air in both cells. Change a block in front
                # of the lens on the first take, then behind it on the RGB take.
                cell = "1062 146 823" if name == "meter" else "1058 146 824"
                actions.extend([f".5 cmd setblock {cell} minecraft:air",
                                f"1.5 cmd setblock {cell} minecraft:sea_lantern",
                                f"2.5 cmd setblock {cell} minecraft:air"])
            actions.extend(["1 set exposure .65", "2 set ev 1", "3 set exposure 1.3",
                            "4 set ambient .06", "5 models"])
            actions.sort(key=lambda action: float(action.split()[0]))

        yield f"""# Disposable QA coast only.
name {name}
frames {139 if reference else 49}
fps 24
out png
every 12
settle 3
preroll 3
weather clear
time 2880
run gamemode spectator
player 1060.5 147 824.5 270 6
{setup}
set denoiser 2
set dlss 2
set spectrum {spectrum}
set bounces 5
set entities {models}
set blockmodels {models}
set modellimit 128
set traced boats
set suntilt 15
{"set reference on" if reference else ""}
set exposure 1.3
cam 0 pos w {WIDE}
""" + "".join(f"at {action}\n" for action in actions)


def check_reference(root, edits=False):
    for name in ("meter", "plain", "restore"):
        with (root / "out" / name / "frames.csv").open(encoding="utf-8", newline="") as stream:
            frames = list(csv.DictReader(stream))
        reference = name != "restore"
        if len(frames) != (139 if reference else 49):
            raise ValueError(f"{name} has {len(frames)} frames")
        count = 0
        # A server command, meshing and the upload cross thread boundaries.
        # Require one restart for each real edit before the next metering
        # action. The no-op command on frame 12 must leave history intact.
        pending = [36, 60] if edits and reference else []
        for i, row in enumerate(frames):
            transport, spp = int(row["transport"]), int(row["reference_spp"])
            if int(row["frame"]) != i or not transport or bool(transport & 32) != reference:
                raise ValueError(f"{name} frame {i} has the wrong transport or frame number")
            if not reference:
                if spp:
                    raise ValueError("Reference setting leaked into the next take")
                continue
            if bool(transport & 1024) != (name == "meter"):
                raise ValueError(f"{name} frame {i} uses the wrong spectrum")
            dimensions = int(row["internal_width"]), int(row["internal_height"])
            if dimensions != (1024, 576):
                raise ValueError(f"{name} frame {i} changed resolution to {dimensions}")
            gain = .65 if 24 <= i < 72 else 1.3
            if not isclose(float(row["exposure"]), gain, abs_tol=1e-5):
                raise ValueError(f"{name} frame {i} expected gain {gain}")
            if pending and i >= pending[0] + 12:
                raise ValueError(f"{name} missing restart after block edit on frame {pending[0]}")
            if pending and i >= pending[0] and spp == 1:
                pending.pop(0)
                expected = 1
            else:
                expected = spp if i == 0 else 1 if i == 96 else count + 1
            if spp < 1 or spp != expected:
                raise ValueError(f"{name} frame {i} accumulated {spp}, expected {expected}")
            count = spp
        print(f"PASS {name} ({len(frames)} frames)")


if __name__ == "__main__":
    args = ArgumentParser(description=__doc__)
    args.add_argument("control", type=Path, help="New film control directory, prepare before launch")
    modes = args.add_mutually_exclusive_group()
    modes.add_argument("--reference", action="store_true", help="Stage two reference shots and one live shot")
    modes.add_argument("--check-reference", action="store_true", help="Check a completed 1280x720 reference run")
    args.add_argument("--edits", action="store_true",
                      help="With a reference mode, insert or verify two geometry changes in each static take")
    args.add_argument("--active", action="store_true",
                      help="With --reference, leave the world ticking for diagnostic replays")
    options = args.parse_args()
    if options.active and (not options.reference or options.edits):
        args.error("--active needs --reference without --edits")
    if options.edits and not (options.reference or options.check_reference):
        args.error("--edits requires --reference or --check-reference")
    root = options.control
    if options.check_reference:
        check_reference(root, options.edits)
        raise SystemExit(0)
    root.mkdir(parents=True, exist_ok=False)
    inbox = root / "inbox"
    inbox.mkdir()
    for index, script in enumerate(reference_shots(options.edits, options.active) if options.reference else shots()):
        name = "ride" if index == 0 else f"s{index}"
        (inbox / f"{name}.shot").write_text(script, encoding="utf-8")
