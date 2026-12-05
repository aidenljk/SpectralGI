"""Create a separate game directory for a streaming benchmark on generated forest terrain."""
import argparse
from pathlib import Path
import shutil
import sys

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import sgienv
from create_atrium import fresh_level, write_function, write_json


def install(game, instance):
    game = game.resolve()
    template = instance.resolve()/".minecraft"
    if template==game:
        raise ValueError("Select a scratch game directory for the flight benchmark.")
    save = game/"saves/Spectral Forest"
    pack = save/"datapacks/spectral_flight"
    pack.mkdir(parents=True, exist_ok=True)
    if not (save/"level.dat").exists():
        (save/"level.dat").write_bytes(fresh_level(forest_benchmark=True))
    write_json(pack/"pack.mcmeta", {"pack":{"pack_format":48,"description":"Spectral GI streaming benchmark"}})
    write_json(pack/"data/minecraft/tags/function/tick.json", {"values":["spectral_flight:tick"]})
    folder=pack/"data/spectral_flight/function"
    write_function(folder,"prepare",["tag @s remove spectral_flight","gamemode spectator @s",
                                    "time set 4300","weather clear"])
    write_function(folder,"go",["tag @s add spectral_flight"])
    write_function(folder,"tick",["execute as @a[tag=spectral_flight] at @s run tp @s ~ ~ ~-0.8 180 32"])
    (game/"mods").mkdir(exist_ok=True)
    shutil.copy2(template/"mods/spectralgi-1.0.0.jar",game/"mods/spectralgi-1.0.0.jar")
    shutil.copy2(template/"options.txt",game/"options.txt")


if __name__=="__main__":
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument("game",type=Path)
    p.add_argument("--instance",type=Path,default=sgienv.instance())
    args=p.parse_args()
    install(args.game,args.instance)
