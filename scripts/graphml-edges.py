# Usage: python3 scripts/graphml-edges.py <file.graphml>
# Prints one line per diplomacy edge: "<LazyModule path> -> <LazyModule path> [color]".
# Group nodes in the graphml are LazyModules; leaf (ellipse) nodes are diplomatic nodes inside them.
import sys, xml.etree.ElementTree as ET
ns = {'g': 'http://graphml.graphdrawing.org/xmlns', 'y': 'http://www.yworks.com/xml/graphml'}
root = ET.parse(sys.argv[1]).getroot()
names = {}
def walk(node, path):
    sub = node.find('g:graph', ns)
    if sub is None:                      # diplomatic node: name it after its LazyModule
        names[node.get('id')] = '/'.join(path)
        return
    lab = node.find('g:data/y:ShapeNode/y:NodeLabel', ns)
    full = path + [lab.text if lab is not None and lab.text else node.get('id')]
    names[node.get('id')] = '/'.join(full)
    for c in sub.findall('g:node', ns):
        walk(c, full)
for n in root.findall('g:graph/g:node', ns):
    walk(n, [])
for e in root.iter('{%s}edge' % ns['g']):
    col = e.find('.//y:LineStyle', ns).get('color')
    arrows = e.find('.//y:Arrows', ns)
    s, t = e.get('source'), e.get('target')
    if arrows is not None and arrows.get('source') == 'standard':   # drawn reversed
        s, t = t, s
    print(f"{names.get(s, s)} -> {names.get(t, t)} [{col}]")
