[CmdletBinding()]
param([Parameter(Mandatory)][string]$OutDir, [string]$ClientPackage)
$ErrorActionPreference = 'Stop'
$out = (New-Item -ItemType Directory -Path $OutDir -Force).FullName
$tmp = [IO.Directory]::CreateDirectory((Join-Path ([IO.Path]::GetTempPath()) ([Guid]::NewGuid().ToString()))).FullName
if (!$ClientPackage) {
    $ClientPackage = Join-Path $tmp 'client.nupkg'
    Invoke-WebRequest 'https://api.nuget.org/v3-flatcontainer/nefarius.vigem.client/1.21.256/nefarius.vigem.client.1.21.256.nupkg' -OutFile $ClientPackage
}
if ((Get-FileHash $ClientPackage).Hash -ne 'FF460031B33E0882CD1166FE2D072D0FE97578480C61ED85DCCFA6C930FDB55E') { throw 'Unexpected ViGEm.Client package digest' }
Add-Type -AssemblyName System.IO.Compression.FileSystem
[IO.Compression.ZipFile]::ExtractToDirectory((Resolve-Path $ClientPackage).Path, $tmp)
$client = Join-Path $out 'Nefarius.ViGEm.Client.dll'
Copy-Item "$tmp/lib/netstandard2.0/Nefarius.ViGEm.Client.dll" $client
$netstandard = "${env:ProgramFiles(x86)}/Reference Assemblies/Microsoft/Framework/.NETFramework/v4.8/Facades/netstandard.dll"
& "$env:WINDIR/Microsoft.NET/Framework64/v4.0.30319/csc.exe" /nologo /target:exe /platform:x64 /optimize+ "/out:$out\MonadoCV10Gamepad.exe" "/reference:$client" "/reference:$netstandard" /reference:System.Security.dll "$PSScriptRoot\Receiver.cs"
if ($LASTEXITCODE) { throw 'C# compilation failed' }
Copy-Item "$PSScriptRoot/README.md","$PSScriptRoot/ViGEm-LICENSE.txt" $out
& "$out\MonadoCV10Gamepad.exe" --self-test
if ($LASTEXITCODE) { throw 'Protocol self-test failed' }
