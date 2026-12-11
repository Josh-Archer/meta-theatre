"""Build a separate, packed solar library with the reviewed LROC and LOLA maps.

Run with blender --background --factory-startup --python art/scripts/author_lunar_relief.py. The original solar_system.blend remains intact.
"""
from pathlib import Path

import bpy

ROOT = Path(__file__).resolve().parents[2]
ART = ROOT / 'art'
MAPS = ART / 'textures/celestial_20261111'
DEST = ART / 'blender/solar_lunar_relief.blend'


def packed(name, data=False):
    image = bpy.data.images.load(str(MAPS / name), check_existing=False)
    if data:
        image.colorspace_settings.name = 'Non-Color'
    if tuple(image.size) != (2048, 1024):
        raise ValueError('Missing or invalid lunar texture')
    image.pack()
    image.filepath = bpy.path.relpath(image.filepath, start=str(DEST.parent))
    return image


if not bpy.app.background:
    raise RuntimeError('Run in background Blender to keep the open project intact')
bpy.ops.wm.open_mainfile(filepath=str(ART / 'blender/solar_system.blend'), load_ui=False, use_scripts=False)

color = packed('moon.png')
normal = packed('moon_normal.png', data=True)
materials = {slot.material for scene in bpy.data.scenes for obj in scene.objects
             for slot in obj.material_slots if slot.material and slot.material.name.lower().startswith('moon |')}
if len(materials) != 2:
    raise ValueError('Expected gallery and seated lunar materials')
for material in materials:
    nodes, links = material.node_tree.nodes, material.node_tree.links
    albedo = next(node for node in nodes if node.type == 'TEX_IMAGE')
    albedo.image = color
    relief = nodes.new('ShaderNodeTexImage')
    relief.image = normal
    relief.location = (albedo.location.x, albedo.location.y - 340)
    tangent = nodes.new('ShaderNodeNormalMap')
    tangent.location = (relief.location.x + 300, relief.location.y)
    links.new(relief.outputs['Color'], tangent.inputs['Color'])
    surface = next((node for node in nodes if node.type == 'BSDF_PRINCIPLED'), None)
    if surface:
        links.new(tangent.outputs['Normal'], surface.inputs['Normal'])
        surface.inputs['Roughness'].default_value = 1.0
        surface.inputs['Specular IOR Level'].default_value = 0.0
    else:
        # The seated lighting reference computes its own dot product with the Sun.
        incidence = next(link for link in links if link.from_node.type == 'NEW_GEOMETRY'
                         and link.from_socket.name == 'Normal' and link.to_node.operation == 'DOT_PRODUCT')
        links.new(tangent.outputs['Normal'], incidence.to_socket)
    material['source'] = 'NASA SVS CGI Moon Kit, LROC color and LOLA elevation, OpenGL +Y north'
bpy.context.window.scene = bpy.data.scenes['SOLAR | Size reference gallery']
bpy.ops.wm.save_as_mainfile(filepath=str(DEST), compress=True)
print('Saved', DEST.name, 'with', len(materials), 'lunar materials')
