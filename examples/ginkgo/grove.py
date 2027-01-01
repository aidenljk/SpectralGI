"""A rooted graph of tapered limbs. Coordinates are local to garden.py."""
import math
import random

from branches import BOLE, TAPER, NEIGHBOURS, STOCK, STEMS, address, plus, shape


def step(a, b):
    return tuple(y - x for x, y in zip(a, b))


def name(a, b):
    d = step(a, b)
    return next(key for key, axis in NEIGHBOURS.items() if axis == d)


class Grove:
    def __init__(self, seed):
        self.rng = random.Random(seed)
        self.wood = {}
        self.parent = {}
        self.tips = []
        self.leaders = {}
        self.sprays = {}

    def trunk(self, x, h, z):
        self.leaders[x,z] = h
        for y in range(-2,h+1):
            self.wood[x,y,z] = 4

    def grow(self, p, q, thick=0, shoots=True):
        # Take the shortest path using straight or diagonal segments.
        # Adjacent limbs can cross without acquiring false connections.
        assert p in self.wood, p
        steps = 0
        while p != q:
            d = step(p, q)
            axes = sorted(range(3), key=lambda i: (abs(d[i]),-i), reverse=True)
            offset = [0, 0, 0]
            for axis in axes[:2]:
                offset[axis] = int(math.copysign(1,d[axis])) if d[axis] else 0
            next_point = plus(p,offset)
            width = 3 if steps + 1 < thick else 2 if steps < thick or steps == 0 and thick else 1
            if next_point not in self.wood:
                self.parent[next_point] = p
            self.wood[next_point] = max(self.wood.get(next_point,0), width)
            p = next_point
            steps += 1
            if shoots and steps >= thick:
                self.tips.append((p, 3 if p != q else 6))
        return p

    def tree(self, x, h, z, lean=1, large=False):
        rng = self.rng
        height = max(4, h - 3)
        self.trunk(x, height, z)
        if large:
            for dx, dz in ((lean, 0), (-lean, 0), (0, 1), (0, -1)):
                self.grow((x,2,z), (x+dx,1,z+dz), 2, False)
                self.grow((x+dx,1,z+dz), (x+dx,0,z+dz), 2, False)
        # A central leader and shorter shoots growing up and out from it.
        self.grow((x,height,z), (x,h+1,z), h-height+1, False)
        self.grow((x,h+1,z), (x+lean,h+4,z+1), 1)
        self.grow((x,h+1,z), (x-lean,h+3,z+1), 1)
        if large:
            self.grow((x+lean,h+4,z+1), (x+lean,h+6,z), 1)
            for dx,dz in ((-1, 2), (2, -1), (-2, -1)):
                self.grow((x+lean,h+4,z+1), (x+dx,h+5,z+dz), 1)
        yaw = rng.uniform(-.38,.38)
        for i in range(10 if large else 6):
            angle = i*2.399963 + yaw
            length = (5.0 if large else 3.9) * (1 - .043*i)
            dx = round(length*math.cos(angle))*lean
            dz = round(length*math.sin(angle))
            floor = max(height-1, h-4+i//2)
            origin = (x,floor,z)
            first = (x+round(dx*.54),floor+2,z+round(dz*.54))
            target = (x+dx, floor+rng.randint(3,5) + i//4, z+dz)
            self.grow(origin,first,2)
            self.grow(first,target,1)
            if large or i%2 == 0:
                side = -1 if i%2 else 1
                self.grow(first,(first[0]+round(-.5*dz)*side,floor+4,first[2]+round(.5*dx)*side),1)
            # A secondary whorl below the tip. Avoid a flat roof.
            self.grow(target,(target[0]+round(dx*.28),target[1]+rng.randint(0,1),
                              target[2]+round(dz*.28)))

    def near(self):
        for route in [
            [(-6,5,1),(-4,6,1),(-3,5,2),(-1,5,2)],
            [(-3,5,2),(-2,4,2),(-2,4,3)],
            [(-4,6,1),(-4,5,2),(-4,4,3)],
            [(-9,5,9),(-7,6,8),(-5,5,6),(-4,5,6)],
            [(11,5,14),(9,6,13),(8,6,11),(7,5,10)],
        ]:
            for i, (a,b) in enumerate(zip(route,route[1:])):
                self.grow(a,b,3 if i == 0 and self.wood[a] == 4 else (i == 1))
        for a,d in [
            ((-1,5,2),"down"), ((-1,5,2),"north"), ((-1,5,2),"west"),
            ((-2,4,2),"down"), ((-2,4,3),"west"), ((-4,4,3),"up"),
        ]:
            self.shoot(a,d)

    def shoot(self, p, direction):
        q = plus(p,NEIGHBOURS[direction])
        x, y, z = q
        if q in self.wood or q in self.sprays or y < 3 or y > 24:
            return False
        if -1 <= x <= 4 and z <= 4 and y < 5 and not (x == -1 and y == 4 and z >= 2):
            return False
        assert p in self.wood
        self.sprays[q] = p
        return True

    def flush(self, place, ground):
        # Prune a whole shoot at the first buried joint. Otherwise thin
        # twigs can bore through the hill and detach the rocks above.
        for p, start in self.parent.items():
            if self.wood.get(p) == 4:
                continue
            x, y, z = p
            if start not in self.wood or y <= ground.get((x, z), -3):
                self.wood.pop(p, None)
        for p,n in self.tips:
            if p not in self.wood:
                continue
            directions = list(NEIGHBOURS)
            self.rng.shuffle(directions)
            for direction in directions:
                if self.shoot(p,direction):
                    n -= 1
                    if not n:
                        break
        for p, width in sorted(self.wood.items()):
            x, y, z = p
            if width == 4:
                # A shoreline tree can stand at the lip of a terrace.
                # Start its flare on the exposed side of the step.
                soil = min(ground.get((x+dx,z+dz), 0)
                           for dx,dz in ((0,0),(-1,0),(1,0),(0,-1),(0,1)))
                if ground.get((x,z), 0) > self.leaders[x,z]:
                    # Entirely buried in a distant ridge. Keep its
                    # foundation solid rather than opening a cavity.
                    soil = ground[x,z]
                height = y - max(soil, 0)
                if height <= 0:
                    place(*p,"dark_oak_wood")
                    continue
                code = BOLE + min(height-1, len(TAPER)-1)
            else:
                code = shape(step(p,self.parent[p]),width)
            place(*p,STEMS[sum(p)&1] + "[" + address(code) + "]")
        for q,p in sorted(self.sprays.items()):
            x, y, z = q
            if p not in self.wood or y <= ground.get((x, z), -3):
                continue
            place(*q,STOCK[name(q,p)] + "_leaves[persistent=true]")
