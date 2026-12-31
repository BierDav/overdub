"""Compare a signed update with the same sources compiled directly by dotkt."""
import functools
import http.server
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import threading
import xml.etree.ElementTree as ET
import zipfile

DOTKT = Path(__file__).resolve().parents[1]
ROOT = DOTKT.parents[1]
CLI = ROOT / 'modules/cli/build/install/overdub/bin/overdub'
BUILD = ROOT / 'build/dotkt'
SOURCES = DOTKT / 'tests/app'


def output(*args, cwd, env=None):
    return subprocess.check_output(args, cwd=cwd, text=True, env=env).strip()


def project(work, name, version, mode=None):
    folder = work / name
    folder.mkdir()
    shutil.copy(SOURCES / 'Shared.kt', folder)
    shutil.copy(SOURCES / ('Store.kt' if mode == 'host' else 'Update.kt'), folder / 'App.kt')
    shutil.copy(SOURCES / ('Main.kt' if mode else 'Reference.kt'), folder / 'Main.kt')
    project = ET.Element('Project', Sdk='DotKt.Sdk')
    props = ET.SubElement(project, 'PropertyGroup')
    ET.SubElement(props, 'TargetFramework').text = 'net10.0'
    ET.SubElement(props, 'OutputType').text = 'Exe'
    ET.SubElement(props, 'AssemblyName').text = 'App'
    if mode:
        ET.SubElement(props, 'OverdubMode').text = mode
        ET.SubElement(props, 'OverdubDirectory').text = str(work / 'release')
        items = ET.SubElement(project, 'ItemGroup')
        ET.SubElement(items, 'PackageReference', Include='Overdub.DotKt', Version=version)
    ET.ElementTree(project).write(folder / 'App.csproj')
    subprocess.run(['dotnet', 'build', '-v', 'quiet'], cwd=folder, check=True)
    return folder / 'bin/Debug/net10.0/App.dll'


def test(work, package):
    with zipfile.ZipFile(package) as archive:
        spec = ET.fromstring(archive.read('Overdub.DotKt.nuspec'))
        version = spec.findtext('.//{*}version')
        for file in ('tools/Host.kt', 'tools/Stdlib.kt', 'tools/overdub-compiler.jar',
                     'lib/net10.0/Overdub.dll', 'lib/net10.0/Overdub.Platform.dll',
                     'buildTransitive/Overdub.DotKt.targets'):
            assert file in archive.namelist(), file
    # NuGet caches packages by ID and version. Always use the archive from this build.
    cache = work / 'packages'
    cache.mkdir()
    os.environ['NUGET_PACKAGES'] = str(cache)
    shutil.copy(DOTKT / 'global.json', work)
    config = ET.parse(DOTKT / 'NuGet.Config')
    ET.SubElement(config.find('packageSources'), 'add', key='local', value=str(package.parent))
    config.write(work / 'NuGet.Config')
    host = project(work, 'host', version, 'host')
    before = output('dotnet', host, cwd=work)
    assert before.startswith('old|old|old|old|old|old|old|old|'), before
    project(work, 'patch', version, 'patch')
    reference = project(work, 'reference', version)
    expected = output('dotnet', reference, cwd=work)
    assert expected.startswith('4,10,4|51|56|75,v4|tri21,shape9|'), expected
    assert expected.endswith('|32|2147483640'), expected
    key = work / 'test.key'
    public = output(CLI, 'keygen', '--one', key, cwd=work).splitlines()[-1].strip('"')
    site = work / 'site'
    output(CLI, 'publish', work / 'release/update.ovd', '--key', key, '--to', site, cwd=work)
    handler = functools.partial(http.server.SimpleHTTPRequestHandler, directory=site)
    with http.server.ThreadingHTTPServer(('127.0.0.1', 0), handler) as server:
        threading.Thread(target=server.serve_forever, daemon=True).start()
        try:
            url = f'http://127.0.0.1:{server.server_port}'
            for mode in ('auto', 'interpret'):
                device = work / ('device-' + mode)
                args = ['dotnet', host, device, public, mode]
                assert output(*args, url, cwd=work) == before
                listing = work / (mode + '.jit')
                env = dict(os.environ, DOTNET_JitDisasm='lambda_method*', DOTNET_JitStdOutFile=str(listing))
                actual = output(*args, cwd=work, env=env)
                if os.environ.get('OVERDUB_CHECK_JIT') == '1':
                    compiled = listing.exists() and 'Closure,long[]):long' in listing.read_text()
                    assert compiled == (mode == 'auto'), (mode, compiled)
                assert actual == expected, (mode, actual, expected)
                assert output(*args, cwd=work) == expected
                print(f'{mode} matched the native build on two starts. {actual}', flush=True)
        finally:
            server.shutdown()


if __name__ == '__main__':
    package = max((BUILD / 'feed').glob('Overdub.DotKt.*.nupkg'), key=lambda p: p.stat().st_mtime_ns)
    with tempfile.TemporaryDirectory(dir=BUILD) as directory:
        test(Path(directory), package)
