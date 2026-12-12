"""Create the Spectral Atrium world and its deterministic Minecraft 1.21.1 data pack."""

import argparse
import gzip
import json
from pathlib import Path
import struct
import time


# Only the handful of NBT types used in a fresh level.dat are needed here.
def string(value):
    data = value.encode('utf-8')
    return struct.pack('>H', len(data)) + data


def nbt_payload(kind, value):
    if kind in (1, 3, 4, 5):
        return struct.pack({1: '>b', 3: '>i', 4: '>q', 5: '>f'}[kind], value)
    if kind == 8:
        return string(value)
    if kind == 9:
        item_type, items = value
        return struct.pack('>Bi', item_type, len(items)) + b''.join(nbt_payload(item_type, item) for item in items)
    if kind == 10:
        return b''.join(bytes([tag]) + string(key) + nbt_payload(tag, child)
                        for key, (tag, child) in value.items()) + b'\0'
    raise ValueError(kind)


def fresh_level(*, forest_benchmark=False):
    layer = lambda count, block: {'height': (3, count), 'block': (8, 'minecraft:' + block)}
    flat = {
        'type': (8, 'minecraft:flat'),
        'settings': (10, {
            'biome': (8, 'minecraft:desert'),
            'features': (1, 0), 'lakes': (1, 0),
            'structure_overrides': (9, (8, [])),
            'layers': (9, (10, [layer(1, 'bedrock'), layer(119, 'stone'),
                               layer(3, 'sandstone'), layer(2, 'sand')])),
        }),
    }
    def noise(preset, source):
        return {'type': (8, 'minecraft:noise'), 'settings': (8, 'minecraft:' + preset),
                'biome_source': (10, source)}
    dims = {
        'overworld': ('overworld', noise('overworld', {'type': (8, 'minecraft:fixed'),
                             'biome': (8, 'minecraft:forest')}) if forest_benchmark else flat),
        'the_nether': ('the_nether', noise('nether', {'type': (8, 'minecraft:multi_noise'),
                                                     'preset': (8, 'minecraft:nether')})),
        'the_end': ('the_end', noise('end', {'type': (8, 'minecraft:the_end')})),
    }
    rules = {'doDaylightCycle': 'false', 'doWeatherCycle': 'false', 'doMobSpawning': 'false',
             'doTraderSpawning': 'false', 'doPatrolSpawning': 'false', 'randomTickSpeed': '0',
             'commandBlockOutput': 'false', 'sendCommandFeedback': 'true', 'spawnRadius': '0'}
    data = {
        'Version': (10, {'Name': (8, '1.21.1'), 'Id': (3, 3955), 'Snapshot': (1, 0), 'Series': (8, 'main')}),
        'DataVersion': (3, 3955), 'version': (3, 19133), 'LevelName': (8, 'Spectral Forest' if forest_benchmark else 'Spectral Atrium'),
        'GameType': (3, 1), 'hardcore': (1, 0), 'Difficulty': (1, 0), 'allowCommands': (1, 1),
        'DragonFight': (10, {'NeedsStateScanning': (1, 1), 'DragonKilled': (1, 0), 'PreviouslyKilled': (1, 0)}),
        'initialized': (1, 1), 'LastPlayed': (4, int(time.time() * 1000)),
        'Time': (4, 3400), 'DayTime': (4, 3400), 'clearWeatherTime': (3, 2000000000),
        'raining': (1, 0), 'thundering': (1, 0),
        'SpawnX': (3, 12), 'SpawnY': (3, 70), 'SpawnZ': (3, 18), 'SpawnAngle': (5, 147.0),
        'DataPacks': (10, {'Enabled': (9, (8, ['vanilla', 'file/spectral_flight' if forest_benchmark else 'file/spectral_atrium'])),
                           'Disabled': (9, (8, ['trade_rebalance', 'bundle']))}),
        'enabled_features': (9, (8, ['minecraft:vanilla'])),
        'GameRules': (10, {key: (8, value) for key, value in rules.items()}),
        'WorldGenSettings': (10, {'seed': (4, 780131707), 'generate_features': (1, int(forest_benchmark)), 'bonus_chest': (1, 0),
            'dimensions': (10, {'minecraft:' + name: (10, {'type': (8, 'minecraft:' + typ),
                                                          'generator': (10, gen)}) for name, (typ, gen) in dims.items()})}),
    }
    return gzip.compress(bytes([10]) + string('') + nbt_payload(10, {'Data': (10, data)}), mtime=0)


class Pavilion:
    def __init__(self):
        self.commands = []

    def fill(self, x1, y1, z1, x2, y2, z2, material):
        self.commands.append(f'fill {x1} {y1} {z1} {x2} {y2} {z2} minecraft:{material}')

    def block(self, x, y, z, material):
        self.commands.append(f'setblock {x} {y} {z} minecraft:{material}')

    def tree(self, x, z, height):
        self.fill(x-2, 64, z-2, x+2, 64, z+2, 'polished_andesite')
        self.fill(x-1, 64, z-1, x+1, 64, z+1, 'moss_block')
        self.fill(x, 65, z, x, 65+height, z, 'birch_log')
        leaves = 'birch_leaves[persistent=true]'
        self.fill(x-2, 64+height, z-1, x+2, 65+height, z+1, leaves)
        self.fill(x-1, 64+height, z-2, x+1, 65+height, z+2, leaves)
        self.fill(x-1, 66+height, z-1, x+1, 66+height, z+1, leaves)
        self.block(x, 67+height, z, leaves)

    def build(self):
        self.fill(-26, 61, -23, 25, 61, 24, 'smooth_sandstone')
        self.fill(-23, 62, -21, 22, 62, 21, 'cut_sandstone')
        self.fill(-21, 63, -18, 20, 63, 19, 'smooth_quartz')
        self.fill(-19, 63, -16, 18, 63, 17, 'smooth_sandstone')
        # Long reflecting basin with a fine mineral inlay and a stepped deep end.
        self.fill(-11, 60, -4, 6, 63, 10, 'smooth_quartz')
        self.fill(-10, 61, -3, 5, 63, 9, 'water[level=0]')
        for x in [-8, -3, 2]:
            self.fill(x, 60, -3, x, 60, 9, 'polished_diorite')
        for z in [-1, 4, 8]:
            self.fill(-10, 60, z, 5, 60, z, 'calcite')
        for x in range(-9, 5, 3):
            self.block(x, 60, 5, 'copper_block')
        self.fill(-10, 61, 7, 5, 61, 9, 'smooth_quartz')
        self.fill(-10, 62, 9, 5, 62, 9, 'quartz_bricks')
        for x in [-7, -2, 3]:
            self.block(x, 61, 8, 'dark_prismarine')
        # A strip of warm timber leads from the overlook to the galleries.
        self.fill(7, 63, -8, 12, 63, 17, 'stripped_spruce_log[axis=z]')
        for z in [-8, -1, 6, 13]:
            self.fill(7, 63, z, 12, 63, z, 'polished_blackstone')
        self.fill(-17, 63, -7, 12, 63, -5, 'polished_diorite')
        # North gallery. Deep shaded bays and small area emitters reveal indirect light.
        self.fill(-18, 64, -18, 15, 70, -18, 'smooth_sandstone')
        self.fill(-18, 64, -17, -18, 70, -8, 'smooth_sandstone')
        self.fill(-17, 64, -17, -16, 69, -9, 'red_terracotta')
        self.fill(-15, 64, -17, -5, 64, -8, 'smooth_quartz')
        self.fill(-5, 65, -17, -5, 69, -10, 'warped_planks')
        self.fill(-18, 70, -18, -4, 70, -7, 'smooth_sandstone')
        self.fill(-18, 71, -18, -4, 71, -7, 'cut_copper')
        self.fill(-17, 65, -7, -17, 69, -7, 'chiseled_sandstone')
        self.fill(-6, 65, -7, -6, 69, -7, 'chiseled_sandstone')
        self.fill(-14, 69, -16, -11, 69, -16, 'sea_lantern')
        self.fill(-15, 65, -15, -13, 65, -14, 'quartz_slab[type=bottom]')
        self.fill(-8, 65, -11, -7, 66, -10, 'white_concrete')
        # Golden timber slats behind three differently absorbing panes reveal parallax.
        self.fill(-2, 64, -16, 14, 70, -16, 'smooth_quartz')
        for x in range(-2, 15, 2):
            self.fill(x, 64, -15, x, 70, -15, 'stripped_acacia_log')
        self.fill(-2, 71, -17, 15, 71, -9, 'smooth_quartz')
        self.fill(-2, 72, -17, 15, 72, -9, 'cut_copper')
        for x, glass in [(-2, 'cyan'), (3, 'orange'), (8, 'magenta')]:
            self.fill(x, 64, -10, x+3, 64, -10, 'polished_deepslate')
            self.fill(x, 65, -10, x+3, 69, -10, glass + '_stained_glass')
            self.fill(x, 70, -10, x+3, 70, -10, 'polished_deepslate')
        self.fill(14, 64, -10, 14, 70, -10, 'stripped_acacia_log')
        # Clear layered and coloured pieces stand on discrete pedestals in hard sun.
        for x, z, width, height, glass in [
            (-14, 2, 2, 5, 'glass'), (-14, -3, 2, 4, 'light_blue_stained_glass'),
            (8, 1, 2, 4, 'glass'), (9, -4, 2, 5, 'yellow_stained_glass'),
        ]:
            self.fill(x-1, 64, z-1, x+width, 64, z+1, 'polished_blackstone')
            self.fill(x, 65, z, x+width-1, 64+height, z, glass)
        # Low evening-light channels and one white pair of spherical-ish test objects.
        for x in [-17, 16]:
            self.fill(x, 64, -5, x, 64, 14, 'polished_andesite')
            for z in [-5, 0, 5, 10, 14]:
                self.block(x, 65, z, 'sea_lantern')
                self.block(x, 66, z, 'smooth_quartz_slab[type=bottom]')
        self.fill(-3, 64, -5, -1, 64, -5, 'polished_andesite')
        self.fill(-3, 65, -5, -1, 66, -5, 'glass')
        self.block(-2, 67, -5, 'glass')
        for x, z, h in [(-19, 12, 4), (17, -13, 5), (-18, -19, 5), (17, 12, 4)]:
            self.tree(x, z, h)
        # Stable standing positions and a walkway for returning to the overview.
        for i in range(6):
            self.fill(10, 64, 12+i, 14, 64+i, 12+i, 'smooth_sandstone')
        self.fill(8, 69, 18, 15, 69, 21, 'cut_sandstone')
        self.fill(8, 64, 20, 15, 68, 21, 'smooth_sandstone')
        self.fill(-20, 64, 16, 7, 64, 16, 'cut_sandstone')
        return self.commands


def write_json(file, value):
    file.parent.mkdir(parents=True, exist_ok=True)
    file.write_text(json.dumps(value, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')


def write_function(folder, name, commands):
    folder.mkdir(parents=True, exist_ok=True)
    (folder / (name + '.mcfunction')).write_text('\n'.join(commands) + '\n', encoding='utf-8')


def install(game):
    save = game / 'saves/Spectral Atrium'
    pack = save / 'datapacks/spectral_atrium'
    pack.mkdir(parents=True, exist_ok=True)
    if not (save / 'level.dat').exists():
        (save / 'level.dat').write_bytes(fresh_level())
    write_json(pack / 'pack.mcmeta', {'pack': {'pack_format': 48, 'description': 'Spectral Atrium · optical material study'}})
    for event in ['load', 'tick']:
        write_json(pack / f'data/minecraft/tags/function/{event}.json', {'values': ['spectral_atrium:' + event]})
    functions = pack / 'data/spectral_atrium/function'
    write_function(functions, 'load', [
        'scoreboard objectives add spectral_scene dummy',
        'execute unless score #built spectral_scene matches 1 run forceload add -32 -32 31 31',
        'execute unless score #built spectral_scene matches 1 run schedule function spectral_atrium:build 10t replace',
    ])
    loaded = [f'execute unless loaded {x} 64 {z} run return run schedule function spectral_atrium:build 10t replace'
              for x in [-32, -16, 0, 16] for z in [-32, -16, 0, 16]]
    commands = loaded + Pavilion().build() + [
        'setworldspawn 12 70 18 147', 'time set 3400', 'weather clear',
        'scoreboard players set #built spectral_scene 1', 'forceload remove -32 -32 31 31',
    ]
    write_function(functions, 'build', commands)
    write_function(functions, 'tick', [
        'execute if score #built spectral_scene matches 1 as @a[tag=!spectral_visited] run function spectral_atrium:welcome'
    ])
    write_function(functions, 'welcome', [
        'function spectral_atrium:overview', 'tag @s add spectral_visited',
    ])
    cameras = {'overview': '12.5 70 18.5 147 19', 'water': '2.5 64 11.6 145 33',
               'glass': '4.5 64 -5.5 -169 1', 'gallery': '-10.5 65 -7.3 166 5',
               'underwater': '-5.5 61.1 1.5 -48 -12'}
    for name, location in cameras.items():
        write_function(functions, name, ['tp @s ' + location])
    print(f'{save} ({len(commands)} construction commands and {len(cameras)} viewpoints)')


if __name__ == '__main__':
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument('game_dir', type=Path)
    install(cli.parse_args().game_dir)
