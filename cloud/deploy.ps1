# Uploads cloud/function to Yandex Cloud as a new version of the "api" function.
# Needs: .tools/yc/yc.exe signed in (yc init), the Firebase key in the repo root, cloud/storage.json
# ({"bucket", "key_id", "secret"} of the bucket's service account). Both secrets are gitignored.
$ErrorActionPreference = "Stop"
$root = Split-Path $PSScriptRoot -Parent
$yc = Join-Path $root ".tools\yc\yc.exe"
$firebaseKey = @(Get-ChildItem $root -Filter "*firebase-adminsdk*.json")
if ($firebaseKey.Count -ne 1) { throw "Expected one Firebase key in $root, found $($firebaseKey.Count)" }

$build = Join-Path $root ".tools\function-build"
if (Test-Path $build) { Remove-Item $build -Recurse -Force }
New-Item -ItemType Directory $build | Out-Null
try {
    Copy-Item "$PSScriptRoot\function\index.py", "$PSScriptRoot\function\requirements.txt", "$PSScriptRoot\storage.json" $build
    Copy-Item $firebaseKey[0].FullName "$build\service-account.json"
    & $yc serverless function version create --function-name api --runtime python312 --entrypoint index.handler `
        --memory 256m --execution-timeout 60s --source-path $build
    if ($LASTEXITCODE -ne 0) { throw "yc failed with code $LASTEXITCODE" }
} finally {
    Remove-Item $build -Recurse -Force
}
