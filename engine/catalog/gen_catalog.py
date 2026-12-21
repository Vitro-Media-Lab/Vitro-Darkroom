#!/usr/bin/env python3
"""Regenerate engine/catalog/modules.json: the module catalog the app builds its panels from.

For every module in PRODUCTION.md's scope: dte_module_schema_json (darktable's params
introspection: every field incl. each array element, type, min/max/default, enum values,
descriptions), dte_module_info_json (display name, darktable groups, flags), the module's
presets (dte_module_presets_json: built-in first) and a section from PRODUCTION.md.
Runs the host build through engine/tests/dte-modtest (no image needed).

usage: gen_catalog.py [--driver /home/claude/work/dte-modtest] [--out modules.json]
"""
import argparse, json, os, re, subprocess, sys, datetime

HERE = os.path.dirname(os.path.abspath(__file__))
BUILD = '/home/claude/work/dt-host/build'
DATADIR = '/home/claude/work/dt-host-data/share/darktable'

SECTIONS = [
    ('raw/base', 'rawprepare temperature highlights demosaic hotpixels cacorrect denoiseprofile lens flip'),
    ('geometry', 'crop ashift'),
    ('tone/color', 'exposure colorin channelmixerrgb colorbalancergb toneequal sigmoid filmicrgb agx '
                   'spektrafilm rgbcurve rgblevels colorzones primaries'),
    ('detail/effects', 'bilat diffuse sharpen hazeremoval cacorrectrgb vignette grain borders contrastntexture'),
    ('output', 'colorout finalscale gamma'),
]
HAND_TUNED = {'spektrafilm', 'exposure', 'channelmixerrgb', 'colorbalancergb', 'toneequal', 'sigmoid',
              'filmicrgb', 'crop', 'ashift'}
INTERNAL = {'gamma', 'finalscale'}  # always on, no user params: no panel
NOTES = {
    'lens': 'Set has_been_set=true together with any user change, else darktable keeps the '
            'autodetected defaults. camera/lens are lensfun names (string fields). His a7R IV '
            'ARW has lens "----" (manual lens): lensfun finds nothing until a lens is named.',
    'crop': 'cx, cy = left, top; cw, ch = right, bottom edge (not width/height), all 0..1 of the '
            'image after the modules before crop. ratio_n/ratio_d: aspect (-1 = free).',
    'ashift': 'rotation in degrees (straighten); lensshift_v / lensshift_h = vertical / horizontal '
              'keystone; shear. cl/cr/ct/cb and last_drawn_* / last_quad_* are internal state of '
              'darktable\'s line drawing and auto crop: hide them.',
    'toneequal': 'band sliders noise .. speculars are EV offsets; no masking UI needed.',
    'temperature': 'red/green/blue/various are channel multipliers (camera coefficients after '
                   'dte_open); preset field is darktable\'s WB preset index.',
    'rgbcurve': 'curve_nodes[channel][node].x/.y with curve_num_nodes[channel] in use; needs a curve '
                'editor (array fields).',
    'colorzones': 'curve[channel][node].x/.y (0 lightness, 1 chroma, 2 hue), curve_num_nodes; '
                  'y = 0.5 means no change; needs a curve editor or presets.',
    'rgblevels': 'levels[channel][0..2] = black, gray, white; channel 0 when autoscale is linked.',
    'channelmixerrgb': 'red[0..3] / green[0..3] / blue[0..3] are the R/G/B rows; saturation[], '
                       'lightness[], grey[] the other tabs; illuminant + adaptation = CAT.',
    'spektrafilm': 'film_hash / paper_hash take the "hash" values of dte_list_film_profiles_json(); '
                   '0 = darktable\'s default (film: Kodak Gold 200 if present, paper: auto).',
    'flip': 'orientation enum; ORIENTATION_NULL = use the EXIF orientation.',
    'borders': 'color[0..2] / frame_color[0..2] are RGB 0..1.',
}


def run(driver, args):
    env = dict(os.environ, DTE_DATADIR=DATADIR, DTE_MODULEDIR=BUILD + '/lib/darktable', DTE_LIBRARY=':memory:',
               DTE_TEST_DIR='/tmp/dte-catalog', DTE_EXTRA_ARGS='')
    subprocess.run(['rm', '-rf', '/tmp/dte-catalog'])
    p = subprocess.run([driver, '-', '-'] + args, env=env, capture_output=True, text=True, timeout=600)
    out = {}
    for line in p.stdout.splitlines():
        m = re.match(r'^(schema|info|presets):(\S+): ok (.*)$', line)
        if m:
            out[(m.group(1), m.group(2))] = json.loads(m.group(3))
        elif re.match(r'^(schema|info|presets):\S+: ERR', line):
            sys.exit('driver failed: ' + line)
    return out


def arrays_of(fields):
    """group array fields: base name -> dims and struct members, for UIs that edit them together"""
    arr = {}
    for f in fields:
        m = re.match(r'^([A-Za-z_]\w*)((?:\[\d+\])+)(?:\.(\w+))?$', f['name'])
        if not m:
            continue
        idx = [int(i) for i in re.findall(r'\d+', m.group(2))]
        a = arr.setdefault(m.group(1), {'dims': [0] * len(idx), 'members': [], 'type': f['type']})
        a['dims'] = [max(d, i + 1) for d, i in zip(a['dims'], idx)]
        if m.group(3) and m.group(3) not in a['members']:
            a['members'].append(m.group(3))
    return arr


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--driver', default='/home/claude/work/dte-modtest')
    ap.add_argument('--out', default=os.path.join(HERE, 'modules.json'))
    o = ap.parse_args()
    ops = [(sec, op) for sec, l in SECTIONS for op in l.split()]
    args = [c for _, op in ops for c in ('schema:' + op, 'info:' + op, 'presets:' + op)]
    out = run(o.driver, args)
    commit = subprocess.run(['git', '-C', '/home/claude/work/dt-host', 'log', '-1', '--format=%h %s'],
                            capture_output=True, text=True).stdout.strip()
    mods = []
    for sec, op in ops:
        schema, info, presets = out[('schema', op)], out[('info', op)], out[('presets', op)]
        mods.append({
            'op': op,
            'name': info['name'],
            'section': sec,
            'groups': info['groups'],
            'aliases': info['aliases'],
            'version': info['version'],
            'hidden': info['hidden'],
            'deprecated': info['deprecated'],
            'one_instance': info['one_instance'],
            'supports_blending': info['supports_blending'],
            'internal': op in INTERNAL,
            'hand_tuned_panel': op in HAND_TUNED,
            'notes': NOTES.get(op, ''),
            'presets': [{k: p[k] for k in ('name', 'label', 'path', 'builtin', 'autoapply')}
                        for p in presets['presets']],
            'arrays': arrays_of(schema['fields']),
            'schema': schema,
        })
    cat = {
        'generated': datetime.datetime.now().strftime('%Y-%m-%d %H:%M'),
        'darktable_tree': commit,
        'dte_ext_version': 1,
        'sections': [s for s, _ in SECTIONS],
        'how_to_use': 'Panels: one control per schema field (type, min, max, default, enum values with '
                      'descriptions); array fields grouped by "arrays". Set values with '
                      'dte_set_params_json(img, op, {"field": value}) using the exact field names '
                      '(enums by name), read them with dte_get_params_json. Schema "default" is the introspection '
                      'default; a module\'s real defaults for an image can differ (darktable reload_defaults, '
                      'e.g. crop cw/ch = 1, white balance from the camera): read current values with '
                      'dte_get_params_json, reset by disabling/re-enabling or a preset. Presets: apply by "name" '
                      'with dte_apply_preset, show "label"/"path". Regenerate: engine/catalog/gen_catalog.py.',
        'modules': mods,
    }
    with open(o.out, 'w') as f:
        json.dump(cat, f, indent=1)
    print('%s: %d modules, %d fields, %d presets, %d KB' % (
        o.out, len(mods), sum(len(m['schema']['fields']) for m in mods),
        sum(len(m['presets']) for m in mods), os.path.getsize(o.out) // 1024))


if __name__ == '__main__':
    main()
