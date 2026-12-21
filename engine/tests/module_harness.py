#!/usr/bin/env python3
"""Module verification harness (host). For every module in PRODUCTION.md's scope, on top of
preset14 with Elijah's ARW, through dte (dte-modtest driver, engine/tests/dte-modtest.c):

  off      module disabled, fit render + 100% zoom render (512x512, center)
  on       module enabled with darktable's defaults, both renders, pipe stats
  param    one non-default param change, both renders, pipe stats, XMP saved
  rt       fresh dte process: open the raw, load that XMP, both renders

Checks per module:
  processed  the module ran: listed in dte_last_pipe_stats_json after the param change
             (fit or zoom) and named in darktable's -d perf log
  errors     every dte call returned 0, no darktable error lines, process exit 0
  differs    the param render differs from the module-off render (mandatory modules that
             cannot be switched off: from the defaults render; finalscale/gamma: n/a)
  stub       no GTK stub was called (run against the stub copy made by host/stub_check.sh,
             where every GUI symbol aborts with "dtgtkstub: GUI stub called")
  xmp        the fresh process renders the saved XMP pixel identical (max abs diff 0)

usage: module_harness.py [--stub] [--only op,op] [--out DIR]
Results: DIR/results.json and DIR/results.md (default engine/tests/results).
"""
import argparse, json, os, re, subprocess, sys, time

HERE = os.path.dirname(os.path.abspath(__file__))
BUILD = '/home/claude/work/dt-host/build'
STUB = '/home/claude/work/dt-host-stub'
DATADIR = '/home/claude/work/dt-host-data/share/darktable'
RAW = '/home/claude/work/samples/DSC01124.ARW'
PRESET = '/home/claude/work/samples/preset14.xmp'

# op -> (section, non-default params JSON or None)
MODULES = [
    ('rawprepare', 'raw/base', {'left': 64, 'top': 64}),
    ('temperature', 'raw/base', {'red': 3.0}),
    ('highlights', 'raw/base', {'mode': 'DT_IOP_HIGHLIGHTS_CLIP', 'clip': 0.6}),
    ('demosaic', 'raw/base', {'demosaicing_method': 'DT_IOP_DEMOSAIC_VNG4'}),
    ('hotpixels', 'raw/base', {'strength': 0.9, 'threshold': 0.01}),
    ('cacorrect', 'raw/base', {'iterations': 'CACORRETC_MULTI_4'}),
    ('denoiseprofile', 'raw/base', {'strength': 3.0}),
    # his ARW has no lens data (adapted manual lens: lens "----"), so name a lensfun lens.
    # has_been_set: without it darktable ignores the params and uses the autodetected defaults
    ('lens', 'raw/base', {'lens': 'FE 85mm f/1.8', 'focal': 85.0, 'aperture': 4.0, 'scale': 1.1,
                          'has_been_set': True}),
    ('flip', 'raw/base', {'orientation': 'ORIENTATION_ROTATE_180_DEG'}),
    ('crop', 'geometry', {'cx': 0.1, 'cy': 0.1, 'cw': 0.9, 'ch': 0.9}),
    ('ashift', 'geometry', {'rotation': 5.0}),
    ('exposure', 'tone/color', {'exposure': 2.0}),
    ('colorin', 'tone/color', {'type': 'DT_COLORSPACE_LIN_REC709'}),
    ('channelmixerrgb', 'tone/color', {'saturation[0]': 0.5, 'green[1]': 1.3}),
    ('colorbalancergb', 'tone/color', {'saturation_global': 0.5, 'shadows_Y': 0.3}),
    ('toneequal', 'tone/color', {'shadows': 1.5, 'midtones': 0.5}),
    ('sigmoid', 'tone/color', {'middle_grey_contrast': 2.5}),
    ('filmicrgb', 'tone/color', {'white_point_source': 2.0}),
    ('agx', 'tone/color', {'look_saturation': 1.6}),
    ('spektrafilm', 'tone/color', {'exposure_ev': 1.0}),
    ('rgbcurve', 'tone/color', {'curve_nodes[0][1].x': 0.6, 'curve_nodes[0][1].y': 0.8}),
    ('rgblevels', 'tone/color', {'levels[0][1]': 0.3}),
    ('colorzones', 'tone/color', dict(('curve[1][%d].y' % k, 0.0) for k in range(20))),
    ('primaries', 'tone/color', {'red_hue': 0.3, 'achromatic_tint_purity': 0.2}),
    ('bilat', 'detail/effects', {'detail': 1.0}),
    ('diffuse', 'detail/effects', {'iterations': 2, 'first': 0.5}),
    ('sharpen', 'detail/effects', {'amount': 1.5}),
    ('hazeremoval', 'detail/effects', {'strength': 0.8}),
    ('cacorrectrgb', 'detail/effects', {'strength': 1.5, 'radius': 10.0}),
    ('vignette', 'detail/effects', {'brightness': -1.0}),
    ('grain', 'detail/effects', {'strength': 60.0}),
    ('borders', 'detail/effects', {'size': 0.25}),
    ('contrastntexture', 'detail/effects', {'gain_medium': 0.6}),
    ('colorout', 'output', {'type': 'DT_COLORSPACE_ADOBERGB'}),
    ('finalscale', 'output', None),
    ('gamma', 'output', None),
]
# output modules: checked on an export (dte renders the screen in sRGB whatever colorout says;
# finalscale only runs in export pipes)
EXPORTED = {'colorout', 'finalscale', 'gamma'}
# finalscale is enabled only in high quality exports (darktable imageio.c disables it otherwise);
# gamma (display encoding) never runs outside darktable's GUI pipes: exports, and so every dte
# pipe, end at colorout (dt_dev_pixelpipe_process_no_gamma). Its history entry still round-trips.
EXPORT_HQ = {'finalscale'}
NOT_RUN_BY_DESIGN = {'gamma'}
MANDATORY = {'rawprepare', 'demosaic', 'colorin', 'colorout', 'gamma', 'finalscale'}
BENIGN = re.compile(r'are you running darktable as root|creating tag|\[dte\]|took .* secs|'
                    r'\[dev_pixelpipe\]|\[dt_dev_load_raw\]|\[export\]|\[memory\]|\[dev_process|'
                    r'\[pixelpipe_process|\[opencl|\[dtvk|\[rawspeed|\[mipmap')
ERRLINE = re.compile(r'error|fail|could not|can\'t|cannot|unknown|invalid|mismatch|abort', re.I)
DRIVER = re.compile(r'^\S.*?: (ok|ERR)( |$)')
FIT = '800x533'
ZOOM = '1.0:512x512:0.5:0.5'


def run(binary, env, args, log):
    t = time.time()
    p = subprocess.run([binary] + args, env=env, capture_output=True, text=True, timeout=900)
    with open(log, 'w') as f:
        f.write('$ %s\n--- stdout\n%s\n--- stderr\n%s\n' % (' '.join(args), p.stdout, p.stderr))
    return p, time.time() - t


def tif_differs(a, b):
    """pixel data of two exported TIFFs differ (PIL), else whole files differ"""
    try:
        from PIL import Image
        ia, ib = Image.open(a), Image.open(b)
        return ia.size == ib.size and ia.tobytes() != ib.tobytes()
    except Exception:
        try:
            return open(a, 'rb').read() != open(b, 'rb').read()
        except OSError:
            return False


def parse_out(stdout):
    res = {}
    for line in stdout.splitlines():
        m = re.match(r'^(\S.*?): (ok|ERR)(?: (.*))?$', line)
        if m:
            res.setdefault(m.group(1), []).append((m.group(2), m.group(3) or ''))
    return res


def ran_ops(stats_text):
    try:
        return {m['op'] for m in json.loads(stats_text).get('modules', [])}
    except Exception:
        return set()


def test_module(op, section, params, binary, env, outdir):
    d = os.path.join(outdir, op)
    os.makedirs(d, exist_ok=True)
    f = lambda n: os.path.join(d, n)
    env = dict(env, DTE_TEST_DIR=f('dte'))
    subprocess.run(['rm', '-rf', f('dte'), f('dte2')])
    a = ['enable:%s:0' % op, 'fit:%s:%s' % (FIT, f('off_fit.ppm')), 'zoom:%s:%s' % (ZOOM, f('off_zoom.ppm')),
         'enable:%s:1' % op, 'fit:%s:%s' % (FIT, f('on_fit.ppm')), 'stats',
         'zoom:%s:%s' % (ZOOM, f('on_zoom.ppm')), 'stats']
    if op in EXPORTED:
        a += ['export:%s:1024:%d' % (f('on.tif'), op in EXPORT_HQ), 'stats']
    if params:
        a += ['set:%s:%s' % (op, json.dumps(params)), 'fit:%s:%s' % (FIT, f('p_fit.ppm')), 'stats',
              'zoom:%s:%s' % (ZOOM, f('p_zoom.ppm')), 'stats']
        if op in EXPORTED:
            a += ['export:%s:1024:0' % f('p.tif'), 'stats']
        final = 'p'
    else:
        final = 'on'
    a += ['xmp:%s' % f('edit.xmp'), 'hist',
          'diff:%s:%s' % (f('off_fit.ppm'), f(final + '_fit.ppm')),
          'diff:%s:%s' % (f('off_zoom.ppm'), f(final + '_zoom.ppm')),
          'diff:%s:%s' % (f('on_fit.ppm'), f(final + '_fit.ppm')),
          'diff:%s:%s' % (f('on_zoom.ppm'), f(final + '_zoom.ppm'))]
    pa, ta = run(binary, env, [RAW, PRESET] + a, f('run_a.log'))
    envb = dict(env, DTE_TEST_DIR=f('dte2'))
    b = ['fit:%s:%s' % (FIT, f('rt_fit.ppm')), 'zoom:%s:%s' % (ZOOM, f('rt_zoom.ppm')),
         'diff:%s:%s' % (f(final + '_fit.ppm'), f('rt_fit.ppm')),
         'diff:%s:%s' % (f(final + '_zoom.ppm'), f('rt_zoom.ppm'))]
    pb, tb = run(binary, envb, [RAW, f('edit.xmp')] + b, f('run_b.log'))

    oa, ob = parse_out(pa.stdout), parse_out(pb.stdout)
    r = {'op': op, 'section': section, 'params': params, 'secs': round(ta + tb, 1)}
    # processed
    stats = [t for st, t in oa.get('stats', []) if st == 'ok']
    last = stats[-3:] if op in EXPORTED else stats[-2:] if params else stats
    ran = set().union(*[ran_ops(s) for s in last]) if last else set()
    # darktable's debug output goes to stdout, next to the driver's own lines
    perf = re.findall(r"processed `%s'" % re.escape(op), pa.stdout + pa.stderr)
    r['processed'] = None if op in NOT_RUN_BY_DESIGN else (op in ran and len(perf) > 0)
    r['processed_detail'] = 'stats:%s perf-lines:%d' % ('yes' if op in ran else 'no', len(perf))
    # errors
    errs = [k + ': ' + t for o in (oa, ob) for k, v in o.items() for st, t in v if st == 'ERR']
    darkerr = [l.strip()[:160] for p in (pa, pb) for l in (p.stdout + '\n' + p.stderr).splitlines()
               if ERRLINE.search(l) and not BENIGN.search(l) and not DRIVER.match(l)]
    r['errors'] = not errs and not darkerr and pa.returncode == 0 and pb.returncode == 0
    r['error_detail'] = (errs + darkerr)[:6] + ([] if pa.returncode == 0 and pb.returncode == 0
                                               else ['exit %d/%d' % (pa.returncode, pb.returncode)])
    # differs
    def diffs(key):
        out = []
        for st, t in key:
            m = re.search(r'mean ([\d.]+) max (\d+)', t)
            out.append((float(m.group(1)), int(m.group(2))) if st == 'ok' and m else None)
        return out
    dl = [v for k, v in oa.items() if k.startswith('diff:')]
    dvals = [diffs(v)[0] for v in dl] if dl else []
    # order of diff commands above: off-fit, off-zoom, on-fit, on-zoom
    dkeys = [k for k in oa if k.startswith('diff:')]
    dmap = dict(zip(dkeys, dvals))
    off_fit = dmap.get('diff:%s:%s' % (f('off_fit.ppm'), f(final + '_fit.ppm')))
    off_zoom = dmap.get('diff:%s:%s' % (f('off_zoom.ppm'), f(final + '_zoom.ppm')))
    on_fit = dmap.get('diff:%s:%s' % (f('on_fit.ppm'), f(final + '_fit.ppm')))
    on_zoom = dmap.get('diff:%s:%s' % (f('on_zoom.ppm'), f(final + '_zoom.ppm')))
    moved = lambda *v: any(x and x[1] > 0 for x in v)
    if op in EXPORTED and params:
        r['differs'] = tif_differs(f('on.tif'), f('p.tif'))
        r['diff_detail'] = 'export on vs param: %s' % r['differs']
    elif params is None:
        r['differs'] = None
    elif op in MANDATORY:
        r['differs'] = moved(off_fit, off_zoom, on_fit, on_zoom)
    else:
        r['differs'] = moved(off_fit, off_zoom)
    if 'diff_detail' not in r:
      r['diff_detail'] = 'vs off fit %s zoom %s; vs defaults fit %s zoom %s' % (off_fit, off_zoom, on_fit, on_zoom)
    # stub
    hits = sorted(set(re.findall(r'dtgtkstub: GUI stub called: (\S+)', pa.stderr + pb.stderr)))
    r['stub'] = not hits if env.get('DTE_STUB') else None
    r['stub_hits'] = hits
    # xmp round trip
    rt = [diffs(v)[0] for k, v in ob.items() if k.startswith('diff:')]
    r['xmp'] = len(rt) == 2 and all(x is not None and x[1] == 0 for x in rt)
    r['xmp_detail'] = str(rt)
    return r


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--stub', action='store_true')
    ap.add_argument('--only')
    ap.add_argument('--out', default=os.path.join(HERE, 'results'))
    ap.add_argument('--driver')
    o = ap.parse_args()
    tree = STUB if o.stub else BUILD
    binary = o.driver or ('/home/claude/work/dte-modtest-stub' if o.stub else '/home/claude/work/dte-modtest')
    env = dict(os.environ, DTE_DATADIR=DATADIR, DTE_MODULEDIR=tree + '/lib/darktable', DTE_LIBRARY=':memory:',
               DTE_EXTRA_ARGS='-d perf', LD_LIBRARY_PATH=tree + '/lib/darktable')
    if o.stub:
        env['DTE_STUB'] = '1'
    os.makedirs(o.out, exist_ok=True)
    only = set(o.only.split(',')) if o.only else None
    results = []
    for op, section, params in MODULES:
        if only and op not in only:
            continue
        r = test_module(op, section, params, binary, env, os.path.join(o.out, 'work'))
        results.append(r)
        flag = lambda v: 'n/a' if v is None else ('PASS' if v else 'FAIL')
        print('%-17s processed %s  errors %s  differs %s  stub %s  xmp %s  (%ss)' % (
            op, flag(r['processed']), flag(r['errors']), flag(r['differs']), flag(r['stub']), flag(r['xmp']),
            r['secs']), flush=True)
    rj = os.path.join(o.out, 'results.json')
    if only and os.path.exists(rj):  # merge into the last full run, keeping module order
        new = {r['op']: r for r in results}
        old = json.load(open(rj))
        results = [new.pop(r['op'], r) for r in old] + list(new.values())
    json.dump(results, open(rj, 'w'), indent=1)
    with open(os.path.join(o.out, 'results.md'), 'w') as f:
        f.write('| module | section | processed | errors | differs | stub | xmp | notes |\n|---|---|---|---|---|---|---|---|\n')
        flag = lambda v: 'n/a' if v is None else ('pass' if v else 'FAIL')
        for r in results:
            notes = []
            if r['processed'] is False: notes.append(r['processed_detail'])
            if r['processed'] is None: notes.append('gamma: display encoding, never in export/dte pipes (by design)')
            if not r['errors']: notes.append('; '.join(r['error_detail']))
            if r['differs'] is False: notes.append(r['diff_detail'])
            if r['stub_hits']: notes.append('stub: ' + ' '.join(r['stub_hits']))
            if not r['xmp']: notes.append('xmp ' + r['xmp_detail'])
            f.write('| %s | %s | %s | %s | %s | %s | %s | %s |\n' % (
                r['op'], r['section'], flag(r['processed']), flag(r['errors']), flag(r['differs']),
                flag(r['stub']), flag(r['xmp']), ' / '.join(notes).replace('|', '/')))
    bad = [r['op'] for r in results if not (r['processed'] is not False and r['errors'] and r['differs'] is not False
                                            and r['stub'] is not False and r['xmp'])]
    print('FAILED: ' + ' '.join(bad) if bad else 'ALL PASS')
    return 1 if bad else 0


if __name__ == '__main__':
    sys.exit(main())
