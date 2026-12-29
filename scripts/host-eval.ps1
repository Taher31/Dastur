# Runs the same prompts + grammar through the host llama.cpp b13805 binary and the same GGUF.
# Usage: .\scripts\host-eval.ps1 -LlamaDir <dir with llama-completion.exe> -Model <Qwen3-0.6B-Q4_K_M.gguf> [-OutDir app\build\host\out]
param(
    [Parameter(Mandatory = $true)][string]$LlamaDir,
    [Parameter(Mandatory = $true)][string]$Model,
    [string]$OutDir = ""
)
$ErrorActionPreference = 'Continue'
[Console]::OutputEncoding = [Text.Encoding]::UTF8
$root = Split-Path -Parent $PSScriptRoot
if (-not $OutDir) { $OutDir = Join-Path $root "app\build\host\out" }
$promptDir = Join-Path $root "app\build\host\prompts"
New-Item -ItemType Directory -Force $OutDir | Out-Null
Get-ChildItem $OutDir -Filter '*.txt' -ErrorAction SilentlyContinue | Remove-Item -Force
$exe = Join-Path $LlamaDir "llama-completion.exe"
$grammar = Join-Path (Split-Path $promptDir -Parent) "grammar.gbnf"
Push-Location $LlamaDir
try {
    foreach ($f in (Get-ChildItem $promptDir -Filter '*.txt' | Sort-Object Name)) {
        $out = Join-Path $OutDir $f.Name
        & $exe -m $Model -f $f.FullName -c 2048 -n 140 --temp 0 --top-k 1 --seed 1 --grammar-file $grammar --no-display-prompt -t 8 --no-warmup -no-cnv 2>$null |
            Out-File -Encoding utf8 $out
        $raw = [string](Get-Content $out -Raw -Encoding UTF8 -ErrorAction SilentlyContinue)
        $raw = ($raw -replace '\[end of text\]', '' -replace "`r?`n", ' ').Trim().TrimStart([char]0xFEFF)
        [IO.File]::WriteAllText($out, $raw, (New-Object System.Text.UTF8Encoding($false)))
        Write-Host ("{0}: {1}" -f $f.BaseName, $raw)
    }
} finally { Pop-Location }
