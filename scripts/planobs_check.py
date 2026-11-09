#!/usr/bin/env python3
"""Evaluate a stored Polaris 'planObsConfig' string with vlbiplanobs and print the
computed values as JSON on stdout.

The stored configuration is the URL query string the EVN Observation Planner posts
back to Polaris:

    ?targetversion=<version>&config=<url-encoded JSON>

where the JSON is a list of [component_id, value] pairs as produced by PlanObs'
'Export to Polaris' button (see gui/callbacks.py export_component_id_properties).

Usage:
    planobs_check.py '<planObsConfig>'

Prints exactly one JSON object to stdout. Any other output (rich prints, loguru,
astropy chatter) is redirected to stderr so stdout stays machine-readable.
Errors are reported inside the JSON ({"ok": false, "error": ...}); the process
exits non-zero only when the invocation itself is wrong.
"""
import contextlib
import json
import sys
from urllib.parse import urlsplit, parse_qsl

import astropy.units as u


def _entries(planobs_config: str) -> dict:
    """Parse the stored config string into {(component id|('type','index')): value}."""
    query = urlsplit(planobs_config).query or planobs_config
    raw = dict(parse_qsl(query)).get('config')
    if raw is None:
        raise ValueError("No 'config' parameter found in PlanObs configuration string.")
    entries = {}
    for component_id, value in json.loads(raw):
        key = (component_id.get('type'), component_id.get('index')) \
            if isinstance(component_id, dict) else component_id
        entries[key] = value
    return entries


def _as_int(value):
    """Coerce a JSON number to int when it has an integer value, else return as-is."""
    if isinstance(value, float) and value.is_integer():
        return int(value)
    return value


def _obs_params(entries: dict) -> dict:
    """Map the config entries to cli.main() kwargs, mirroring the PlanObs GUI
    (compute_observation_realtime in gui/main.py)."""
    from vlbiplanobs import observation
    from vlbiplanobs.gui import validation

    band = validation.band_name_from_index(_as_int(entries.get('band-slider')))
    if band is None:
        raise ValueError("No observing band selected in PlanObs configuration.")

    e_evn = bool(entries.get('switch-specify-e-evn'))
    raw_selected = entries.get('switches-antennas') or []
    all_selected = validation.clean_station_codenames(raw_selected)
    stations = sorted(ant for ant in all_selected
                      if observation._STATIONS[ant].has_band(band)
                      and (not e_evn or observation._STATIONS[ant].real_time))
    excluded = {ant: ('not real-time capable' if e_evn and not observation._STATIONS[ant].real_time
                      else 'band not available')
                for ant in all_selected if ant not in stations}
    excluded.update({str(ant): 'unknown station' for ant in raw_selected
                     if isinstance(ant, str) and ant not in all_selected})
    if not stations:
        raise ValueError("No valid stations selected in PlanObs configuration.")

    start_time = None
    if entries.get('switch-specify-epoch') and entries.get('startdate') and entries.get('starttime'):
        start_time = validation.parse_start_time(entries['startdate'], entries['starttime'])

    duration = validation.validate_duration(entries.get('duration'))

    return {
        'band': band,
        'stations': stations,
        'excludedStations': excluded,
        'networks': [name for name in observation._NETWORKS
                     if entries.get(('network-switch', name))],
        'targets': validation.clean_target_specs(entries.get('store-targets')),
        'start_time': start_time,
        'duration': duration * u.h if duration is not None else None,
        'ontarget': validation.ontarget_from_percent(entries.get('onsourcetime')),
        'datarate': validation.validate_datarate(entries.get('datarate')) * u.Mbit / u.s,
        'subbands': validation.validate_subbands(entries.get('subbands')),
        'channels': validation.validate_channels(entries.get('channels')),
        'polarizations': validation.validate_polarizations(_as_int(entries.get('pols'))),
        'inttime': validation.validate_inttime(entries.get('inttime')) * u.s,
    }


def _quantity_or_none(value, unit):
    return None if value is None else value.to(unit).value


def _compute_one(spec, params: dict) -> dict:
    """Run cli.main for a single target spec (as the GUI does per tab) and collect
    the values that can be compared to a technical goal."""
    from vlbiplanobs import cli, sources

    if spec is None:
        return {'ok': False, 'error': 'No target specified'}

    obs = cli.main(band=params['band'], stations=params['stations'], targets=[spec],
                   duration=params['duration'], ontarget=params['ontarget'],
                   start_time=params['start_time'], datarate=params['datarate'],
                   subbands=params['subbands'], channels=params['channels'],
                   polarizations=params['polarizations'], inttime=params['inttime'])

    entry: dict = {'ok': True, 'error': None, 'spec': spec, 'sources': obs.sourcenames,
                   'durationH': obs.duration.to(u.h).value}

    rms = obs.thermal_noise()
    if isinstance(rms, dict):
        entry['thermalNoiseJy'] = {name: _quantity_or_none(q, u.Jy / u.beam)
                                   for name, q in rms.items()}
    else:
        entry['thermalNoiseJy'] = _quantity_or_none(rms, u.Jy / u.beam)

    entry['beamMas'] = {
        src: {'bmaj': b['bmaj'].to(u.mas).value,
              'bmin': b['bmin'].to(u.mas).value,
              'pa': b['pa'].to(u.deg).value}
        for src, b in obs.synthesized_beam().items()
    }

    longest = obs.longest_baseline()
    shortest = obs.shortest_baseline()
    entry['baselinesKm'] = {
        src: {'longest': {'stations': longest[src][0], 'length': longest[src][1].to(u.km).value},
              'shortest': {'stations': shortest[src][0], 'length': shortest[src][1].to(u.km).value},
              # largest angular scale, same NRAO approximation PlanObs uses for the beam
              'largestScaleMas': (2.063e8 * u.mas / (shortest[src][1] / obs.wavelength)
                                  .decompose().value).value}
        for src in shortest
    }
    if not shortest and obs.sourcenames:
        entry['ok'] = False
        entry['error'] = 'No source is observable by the selected array.'

    try:
        entry['timeSmearingArcsec'] = obs.time_smearing().to(u.arcsec).value
        entry['bandwidthSmearingArcsec'] = obs.bandwidth_smearing().to(u.arcsec).value
    except sources.SourceNotVisible:
        entry['timeSmearingArcsec'] = None
        entry['bandwidthSmearingArcsec'] = None

    sun = obs.sun_constraint()
    sun_seps = [sep for sep in sun.values() if sep is not None]
    entry['sunConstraintDeg'] = min(sep.to(u.deg).value for sep in sun_seps) if sun_seps else None

    entry['datasizeGB'] = _quantity_or_none(obs.datasize(), u.GB)
    return entry


def _run(planobs_config: str) -> dict:
    entries = _entries(planobs_config)
    params = _obs_params(entries)

    result = {
        'ok': True,
        'error': None,
        'warnings': [],
        'band': params['band'],
        'frequencyGHz': 30.0 / float(params['band'].replace('cm', '')),
        'stations': params['stations'],
        'excludedStations': params['excludedStations'],
        'networks': params['networks'],
        'durationH': _quantity_or_none(params['duration'], u.h),
        'ontargetFraction': params['ontarget'],
        'startTimeUTC': None if params['start_time'] is None else params['start_time'].isot,
        'datarateMbps': params['datarate'].to(u.Mbit / u.s).value,
        'subbands': params['subbands'],
        'channels': params['channels'],
        'totalChannels': params['subbands'] * params['channels'],
        'polarizations': params['polarizations'],
        'inttimeS': params['inttime'].to(u.s).value,
        'targets': {},
    }

    for spec in (params['targets'] or [None]):
        key = spec if spec is not None else '(no target specified)'
        try:
            result['targets'][key] = _compute_one(spec, params)
        except Exception as e:
            result['targets'][key] = {'ok': False, 'error': f'{type(e).__name__}: {e}', 'spec': spec}
        if not result['targets'][key]['ok']:
            result['ok'] = False

    if not params['targets']:
        result['warnings'].append('No target sources in the PlanObs configuration; '
                                  'values are source-independent estimates.')
    return result


def main() -> int:
    if len(sys.argv) > 1:
        config_str = sys.argv[1]
    elif not sys.stdin.isatty():
        config_str = sys.stdin.read()
    else:
        print('usage: planobs_check.py \'<planObsConfig>\'', file=sys.stderr)
        return 2

    with contextlib.redirect_stdout(sys.stderr):
        # Keep stdout pure JSON: rich prints inside cli.main go to stderr.
        try:
            result = _run(config_str)
        except Exception as e:
            result = {'ok': False, 'error': f'{type(e).__name__}: {e}', 'warnings': [],
                      'targets': {}}
    print(json.dumps(result))
    return 0


if __name__ == '__main__':
    sys.exit(main())
