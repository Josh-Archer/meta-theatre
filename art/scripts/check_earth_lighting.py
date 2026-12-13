"""Exercise the three runtime Earth shaders and meshes on desktop EGL.

Run with an output directory. Requires moderngl, numpy and Pillow.
"""
import argparse
import json
import math
import re
import struct
from pathlib import Path

import moderngl as gl
import numpy as np
from PIL import Image

ROOT = Path(__file__).resolve().parents[2] / "app/src"
ASSETS = ROOT / "main/assets"
SHADERS = ROOT / "shaders"
SIZE = (880, 880)
parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("output", type=Path)
output = parser.parse_args().output
output.mkdir(parents=True, exist_ok=True)
ctx = gl.create_standalone_context(require=450, backend="egl")
shim = """
struct Primitive { mat4 objectFromWorld; };
const Primitive g_PrimitiveUniform = Primitive(mat4(1.0));
vec3 getEyeCenter() { return vec3(0, 0, 10000); }
float linear_to_srgb(float v) { return v <= .0031308 ? 12.92*v : 1.055*pow(v,1./2.4)-.055; }
vec3 linear_to_srgb(vec3 v) {
    return vec3(linear_to_srgb(v.x),linear_to_srgb(v.y),linear_to_srgb(v.z));
}
"""
vertex = """#version 450
in vec3 position; in vec3 normal; in vec2 uv;
layout(location=0) out EarthVertex {vec2 uv; vec3 localNormal; vec3 localPosition;} earth;
void main() {
    earth.uv=uv; earth.localNormal=normal; earth.localPosition=position;
    gl_Position=vec4(position.xy/1.045,-position.z*.5,1);
}
"""


def layer(name):
    data = (ASSETS / f"earth_dynamic_{name}.glb").read_bytes()
    size = struct.unpack_from("<I", data, 12)[0]
    doc = json.loads(data[20:20 + size])
    prim = doc["meshes"][0]["primitives"][0]

    def array(index):
        acc = doc["accessors"][index]
        view = doc["bufferViews"][acc["bufferView"]]
        dtype = np.dtype({5126: "<f4", 5123: "<u2", 5125: "<u4"}[acc["componentType"]])
        width = {"VEC3": 3, "VEC2": 2, "SCALAR": 1}[acc["type"]]
        offset = 28 + size + view.get("byteOffset", 0) + acc.get("byteOffset", 0)
        return np.ndarray((acc["count"], width), dtype, data, offset=offset,
                          strides=(view.get("byteStride", width * dtype.itemsize), dtype.itemsize))

    source = (SHADERS / f"earth_{name}.frag").read_text()
    source = source.replace('#include "earth_fragment.glsl"', (SHADERS / "earth_fragment.glsl").read_text())
    source = source.replace("#include <data/shaders/common.glsl>", shim)
    source = re.sub(r"^#extension.*\n", "", source, flags=re.M).replace("set = 3, ", "")
    program = ctx.program(vertex_shader=vertex, fragment_shader=source)
    attrs = ["POSITION", "NORMAL", "TEXCOORD_0"]
    fields = [(ctx.buffer(array(prim["attributes"][a]).tobytes()), fmt, var)
              for a, fmt, var in zip(attrs, ["3f", "3f", "2f"], ["position", "normal", "uv"])
              if var in program]
    indices = ctx.buffer(array(prim["indices"]).astype("u4").tobytes())
    return ctx.vertex_array(program, fields, indices)


def texture(filename):
    with Image.open(ASSETS / "earth" / filename) as image:
        # SRGB8_ALPHA8 decodes RGB in hardware and leaves cloud density linear.
        tex = ctx.texture(image.size, 4, image.convert("RGBA").tobytes(), internal_format=0x8C43)
    tex.repeat_y = False
    tex.build_mipmaps()
    tex.filter = (gl.LINEAR_MIPMAP_LINEAR, gl.LINEAR)
    return tex


maps = [texture(f) for f in ("day.jpg", "night.jpg", "normal.jpg", "ocean.jpg", "clouds.png")]
surface, clouds, air = map(layer, ("surface", "clouds", "atmosphere"))
uniforms = ctx.buffer(reserve=32)
uniforms.bind_to_uniform_block(0)
fbo = ctx.framebuffer([ctx.texture(SIZE, 4, dtype="f4")], ctx.depth_renderbuffer(SIZE))
fbo.use()
ctx.enable(gl.DEPTH_TEST | gl.CULL_FACE)
ctx.blend_func = gl.SRC_ALPHA, gl.ONE_MINUS_SRC_ALPHA


def render(sun, weather):
    uniforms.write(np.array([*sun, 1, weather, 0, 0, 0], dtype="f4").tobytes())
    fbo.clear(0, 0, 0, 1, depth=1)
    ctx.disable(gl.BLEND)
    for i, tex in enumerate(maps, 1):
        tex.use(i)
    surface.render()
    ctx.enable(gl.BLEND)
    maps[-1].use(1)
    clouds.render()
    air.render()
    rgb = np.frombuffer(fbo.read(components=3, dtype="f4"), "f4").reshape(*SIZE, 3)
    assert np.isfinite(rgb).all() and rgb.min() >= 0 and rgb.max() < 6
    return rgb


results = []
for phase in (0, 40, 75, 90, 120, 155, 180):
    a = math.radians(phase)
    sun = (-10000 * math.sin(a), 0, 10000 * math.cos(a))
    rgb = render(sun, 0)
    results.append(dict(phase=phase, mean=float(rgb.mean()), peak=float(rgb.max())))
    assert rgb.max() > 0.01
    if phase in (40, 75, 120):
        encoded = np.where(rgb <= .0031308, 12.92 * rgb, 1.055 * rgb ** (1 / 2.4) - .055)
        Image.fromarray((encoded[::-1].clip(0, 1) * 255).round().astype("u1")).save(output / f"earth-{phase}.png")
assert results[0]["mean"] > 8 * results[-1]["mean"]
assert all(a["mean"] > b["mean"] for a, b in zip(results, results[1:]))
for pole in (-10000, 10000):
    render((0, pole, 0), 1)  # exercise the profile branch with the static map
(output / "earth.json").write_text(json.dumps(results, indent=2))
print("Earth phase sweep and polar lighting passed")
