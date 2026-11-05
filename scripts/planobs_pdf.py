#!/usr/bin/env python3
"""Generate the PlanObs 'EVN Observation Planner - Summary Report' pdf for each
given stored Polaris 'planObsConfig' string, using vlbiplanobs' built-in report
export (vlbiplanobs.report.write_observation_report).

The config strings are the same ones parsed by planobs_check.py (whose
_entries/_obs_params are reused here), so a config that passes the check script
evaluates identically here.

Usage:
    planobs_pdf.py <output_dir> '<planObsConfig>' ['<planObsConfig>' ...]

Writes <output_dir>/planobs_<i>.pdf per config (i = position in argv) and prints
exactly one JSON object to stdout:

    {"files":  [{"index": i, "file": "planobs_<i>.pdf"}, ...],
     "errors": [{"index": i, "error": "..."}, ...]}

Any other output (rich prints, loguru, astropy chatter) is redirected to stderr
so stdout stays machine-readable. The process exits non-zero only when the
invocation itself is wrong; per-config failures are reported inside the JSON.
"""
import contextlib
import json
import sys
from pathlib import Path

from planobs_check import _entries, _obs_params


def _generate_one(planobs_config: str, output_dir: Path, index: int) -> str:
    """Evaluate one stored config and write its summary pdf; return the filename."""
    from vlbiplanobs import cli
    from vlbiplanobs.report import write_observation_report

    params = _obs_params(_entries(planobs_config))
    if not params['targets']:
        raise ValueError("No target sources in the PlanObs configuration.")

    obs = cli.main(band=params['band'], stations=params['stations'],
                   targets=params['targets'], duration=params['duration'],
                   ontarget=params['ontarget'], start_time=params['start_time'],
                   datarate=params['datarate'], subbands=params['subbands'],
                   channels=params['channels'],
                   polarizations=params['polarizations'], inttime=params['inttime'])
    path = write_observation_report(obs, str(output_dir / f"planobs_{index}.pdf"))
    return path.name


def _run(output_dir: Path, configs: list) -> dict:
    files = []
    errors = []
    for i, config in enumerate(configs):
        try:
            files.append({'index': i, 'file': _generate_one(config, output_dir, i)})
        except Exception as e:
            errors.append({'index': i, 'error': f'{type(e).__name__}: {e}'})
    return {'files': files, 'errors': errors}


def main() -> int:
    if len(sys.argv) < 3:
        print('usage: planobs_pdf.py <output_dir> '
              "'<planObsConfig>' ['<planObsConfig>' ...]", file=sys.stderr)
        return 2

    output_dir = Path(sys.argv[1]).expanduser()
    if not output_dir.is_dir():
        print(json.dumps({'files': [], 'errors': [{'index': -1, 'error':
              f"Output directory '{output_dir}' does not exist."}]}))
        return 0

    with contextlib.redirect_stdout(sys.stderr):
        # Keep stdout pure JSON: rich prints inside vlbiplanobs go to stderr.
        result = _run(output_dir, sys.argv[2:])
    print(json.dumps(result))
    return 0


if __name__ == '__main__':
    sys.exit(main())
