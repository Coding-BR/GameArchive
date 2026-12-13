#requires -Version 5.1
$ErrorActionPreference = 'Stop'

Add-Type -AssemblyName System.Windows.Forms
Add-Type -AssemblyName System.Drawing
Add-Type -AssemblyName System.Security
[System.Windows.Forms.Application]::EnableVisualStyles()

$script:projectRoot = (Resolve-Path -LiteralPath $PSScriptRoot).Path
if (-not (Test-Path -LiteralPath (Join-Path $script:projectRoot 'config.example.toml'))) {
    [System.Windows.Forms.MessageBox]::Show('config.example.toml não foi encontrado ao lado deste script.', 'GameArchive') | Out-Null
    exit 1
}

$localData = Join-Path $env:LOCALAPPDATA 'GameArchive'
New-Item -ItemType Directory -Path $localData -Force | Out-Null
$script:tokenPath = Join-Path $localData 'github-token.dpapi'
$script:settingsPath = Join-Path $localData 'settings.json'
$script:tokenEntropy = [System.Text.Encoding]::UTF8.GetBytes('GameArchive.Local.GitHubToken.v1')
$script:outputDirectory = Join-Path $script:projectRoot 'GameArchive'
$script:containerName = 'gamearchive-ui-' + $PID
$script:lastProgressLine = ''
$script:isPaused = $false

$form = New-Object System.Windows.Forms.Form
$form.Text = 'GameArchive local — painel do acervo'
$form.StartPosition = 'CenterScreen'
$form.ClientSize = New-Object System.Drawing.Size(1160, 810)
$form.MinimumSize = New-Object System.Drawing.Size(1000, 740)
$form.Font = New-Object System.Drawing.Font('Segoe UI', 9)

$title = New-Object System.Windows.Forms.Label
$title.Text = 'GameArchive'
$title.Font = New-Object System.Drawing.Font('Segoe UI Semibold', 18)
$title.Location = New-Object System.Drawing.Point(18, 10)
$title.AutoSize = $true
$form.Controls.Add($title)

$description = New-Object System.Windows.Forms.Label
$description.Text = 'Catálogos, links e espelhos locais; downloads controlados pelo Docker.'
$description.Location = New-Object System.Drawing.Point(20, 47)
$description.AutoSize = $true
$form.Controls.Add($description)

$tokenLabel = New-Object System.Windows.Forms.Label
$tokenLabel.Text = 'Token GitHub (campo oculto; token somente leitura)'
$tokenLabel.Location = New-Object System.Drawing.Point(20, 76)
$tokenLabel.AutoSize = $true
$form.Controls.Add($tokenLabel)

$script:tokenBox = New-Object System.Windows.Forms.TextBox
$script:tokenBox.Location = New-Object System.Drawing.Point(20, 99)
$script:tokenBox.Size = New-Object System.Drawing.Size(850, 27)
$script:tokenBox.UseSystemPasswordChar = $true
$script:tokenBox.Anchor = 'Top, Left, Right'
$form.Controls.Add($script:tokenBox)

$saveTokenButton = New-Object System.Windows.Forms.Button
$saveTokenButton.Text = 'Salvar token'
$saveTokenButton.Location = New-Object System.Drawing.Point(885, 97)
$saveTokenButton.Size = New-Object System.Drawing.Size(250, 31)
$saveTokenButton.Anchor = 'Top, Right'
$form.Controls.Add($saveTokenButton)

$tokenNote = New-Object System.Windows.Forms.Label
$tokenNote.Text = 'O botão salva com DPAPI no perfil deste Windows; o token não vai para o TOML nem para os logs.'
$tokenNote.Location = New-Object System.Drawing.Point(20, 129)
$tokenNote.Size = New-Object System.Drawing.Size(1120, 19)
$tokenNote.Anchor = 'Top, Left, Right'
$form.Controls.Add($tokenNote)

$destinationLabel = New-Object System.Windows.Forms.Label
$destinationLabel.Text = 'Pasta de saída:'
$destinationLabel.Location = New-Object System.Drawing.Point(20, 153)
$destinationLabel.AutoSize = $true
$form.Controls.Add($destinationLabel)

$script:destinationBox = New-Object System.Windows.Forms.TextBox
$script:destinationBox.Location = New-Object System.Drawing.Point(120, 150)
$script:destinationBox.Size = New-Object System.Drawing.Size(890, 26)
$script:destinationBox.ReadOnly = $true
$script:destinationBox.Anchor = 'Top, Left, Right'
$form.Controls.Add($script:destinationBox)

$browseButton = New-Object System.Windows.Forms.Button
$browseButton.Text = 'Selecionar pasta…'
$browseButton.Location = New-Object System.Drawing.Point(1020, 148)
$browseButton.Size = New-Object System.Drawing.Size(115, 30)
$browseButton.Anchor = 'Top, Right'
$form.Controls.Add($browseButton)

$script:metricLabels = @{}
$metricNames = @('Projetos no catálogo', 'Baixados', 'Faltam para baixar', 'Espaço ocupado', 'Atividade atual')
$metricX = @(20, 245, 440, 630, 835)
$metricW = @(210, 180, 180, 195, 300)
for ($i = 0; $i -lt $metricNames.Count; $i++) {
    $label = New-Object System.Windows.Forms.Label
    $label.Text = $metricNames[$i] + ': —'
    $label.Location = New-Object System.Drawing.Point($metricX[$i], 184)
    $label.Size = New-Object System.Drawing.Size($metricW[$i], 25)
    $label.AutoEllipsis = $true
    if ($i -eq 4) { $label.Anchor = 'Top, Left, Right' }
    $script:metricLabels[$metricNames[$i]] = $label
    $form.Controls.Add($label)
}

$script:buttons = @()
$script:runspace = $null
$script:powershell = $null
$script:asyncHandle = $null
$script:pauseButton = $null

function Save-GitHubToken {
    $token = $script:tokenBox.Text
    if ([string]::IsNullOrWhiteSpace($token)) {
        [System.Windows.Forms.MessageBox]::Show('Cole o token no campo antes de salvar.', 'Token vazio') | Out-Null
        return
    }
    $plainBytes = [System.Text.Encoding]::UTF8.GetBytes($token)
    try {
        $protectedBytes = [System.Security.Cryptography.ProtectedData]::Protect(
            $plainBytes, $script:tokenEntropy, [System.Security.Cryptography.DataProtectionScope]::CurrentUser
        )
        [System.IO.File]::WriteAllBytes($script:tokenPath, $protectedBytes)
        $script:statusLabel.Text = 'Token salvo criptografado para esta conta do Windows.'
    } finally {
        [Array]::Clear($plainBytes, 0, $plainBytes.Length)
    }
}

function Load-GitHubToken {
    if (-not (Test-Path -LiteralPath $script:tokenPath)) { return }
    $plainBytes = $null
    try {
        $protectedBytes = [System.IO.File]::ReadAllBytes($script:tokenPath)
        $plainBytes = [System.Security.Cryptography.ProtectedData]::Unprotect(
            $protectedBytes, $script:tokenEntropy, [System.Security.Cryptography.DataProtectionScope]::CurrentUser
        )
        $script:tokenBox.Text = [System.Text.Encoding]::UTF8.GetString($plainBytes)
        $script:statusLabel.Text = 'Token protegido carregado do perfil do Windows.'
    } catch {
        $script:statusLabel.Text = 'Token protegido ilegível; cole e salve um token novo.'
    } finally {
        if ($null -ne $plainBytes) { [Array]::Clear($plainBytes, 0, $plainBytes.Length) }
    }
}

function Remove-SavedGitHubToken {
    if (-not (Test-Path -LiteralPath $script:tokenPath)) {
        $script:tokenBox.Clear()
        $script:statusLabel.Text = 'Não havia token salvo.'
        return
    }
    $choice = [System.Windows.Forms.MessageBox]::Show(
        'Apagar o token criptografado salvo para esta conta do Windows?', 'Apagar token',
        [System.Windows.Forms.MessageBoxButtons]::YesNo, [System.Windows.Forms.MessageBoxIcon]::Question
    )
    if ($choice -eq [System.Windows.Forms.DialogResult]::Yes) {
        Remove-Item -LiteralPath $script:tokenPath -Force
        $script:tokenBox.Clear()
        $script:statusLabel.Text = 'Token salvo apagado.'
    }
}

function Save-Settings {
    $settings = [pscustomobject]@{ outputDirectory = $script:outputDirectory }
    [System.IO.File]::WriteAllText($script:settingsPath, ($settings | ConvertTo-Json), (New-Object System.Text.UTF8Encoding($false)))
}

function Set-OutputDirectory {
    param([string]$Path)
    if ([string]::IsNullOrWhiteSpace($Path)) { return }
    $resolved = [System.IO.Path]::GetFullPath($Path)
    New-Item -ItemType Directory -Path $resolved -Force | Out-Null
    $script:outputDirectory = $resolved
    $script:destinationBox.Text = $resolved
    Save-Settings
}

function Write-GameArchiveConfig {
    $template = [System.IO.File]::ReadAllText((Join-Path $script:projectRoot 'config.example.toml'))
    $config = [regex]::Replace($template, '(?m)^data_root\s*=\s*".*"\s*$', 'data_root = "/archive"', 1)
    $configPath = Join-Path $script:outputDirectory '.gamearchive-gui.toml'
    [System.IO.File]::WriteAllText($configPath, $config, (New-Object System.Text.UTF8Encoding($false)))
    return $configPath
}

function Get-ArchiveDockerPrefix {
    param([string]$ConfigPath)
    $arguments = 'run --rm --name ' + $script:containerName + ' --label gamearchive.ui=true'
    $arguments += ' -e GITHUB_TOKEN'
    $arguments += ' -v gamearchive-cargo-registry:/usr/local/cargo/registry -v gamearchive-cargo-git:/usr/local/cargo/git'
    $arguments += ' -v "' + $script:projectRoot + ':/work" -v "' + $script:outputDirectory + ':/archive" -w /work '
    $arguments += 'rust:1.90-slim '
    return $arguments
}

function Get-ActionArguments {
    param([string]$Action, [bool]$NeedsGit, [string]$ConfigPath)
    $prefix = Get-ArchiveDockerPrefix -ConfigPath $ConfigPath
    $cli = 'cargo run -- --config /archive/.gamearchive-gui.toml ' + $Action
    if ($NeedsGit) {
        return $prefix + 'sh -c "DEBIAN_FRONTEND=noninteractive apt-get update && DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends git ca-certificates && ' + $cli + '"'
    }
    return $prefix + $cli
}

function Format-Bytes {
    param([int64]$Bytes)
    if ($Bytes -ge 1TB) { return ('{0:N2} TB' -f ($Bytes / 1TB)) }
    if ($Bytes -ge 1GB) { return ('{0:N2} GB' -f ($Bytes / 1GB)) }
    if ($Bytes -ge 1MB) { return ('{0:N1} MB' -f ($Bytes / 1MB)) }
    return ('{0:N1} KB' -f ($Bytes / 1KB))
}

function Import-ProjectsJson {
    param([string]$Json)
    if ([string]::IsNullOrWhiteSpace($Json)) { return }
    $projects = @($Json | ConvertFrom-Json)
    $script:projectTable.Rows.Clear()
    foreach ($project in $projects) {
        $state = [string]$project.archive_state
        if ([string]::IsNullOrWhiteSpace($state)) { $state = 'metadados' }
        [void]$script:projectTable.Rows.Add(
            [string]$project.title,
            [string]$project.repository_url,
            $state,
            [string]$project.license_spdx,
            [string]$project.project_types
        )
    }
    $downloaded = @($projects | Where-Object { $_.archive_state -eq 'archived' }).Count
    $pending = @($projects | Where-Object { $_.archive_state -ne 'archived' }).Count
    $script:metricLabels['Projetos no catálogo'].Text = 'Projetos no catálogo: ' + $projects.Count
    $script:metricLabels['Baixados'].Text = 'Baixados: ' + $downloaded
    $script:metricLabels['Faltam para baixar'].Text = 'Faltam para baixar: ' + $pending
}

function Add-GameArchiveButton {
    param([string]$Text, [int]$X, [string]$Action, [bool]$NeedsToken, [bool]$NeedsGit)
    $button = New-Object System.Windows.Forms.Button
    $button.Text = $Text
    $button.Location = New-Object System.Drawing.Point($X, 214)
    $button.Size = New-Object System.Drawing.Size(210, 35)
    $startActionCommand = Get-Command Start-GameArchiveAction
    $button.Add_Click({
        param($sender, $eventArgs)
        & $startActionCommand -Action $Action -NeedsToken $NeedsToken -NeedsGit $NeedsGit
    }.GetNewClosure())
    $form.Controls.Add($button)
    $script:buttons += $button
}

function Start-GameArchiveAction {
    param([string]$Action, [bool]$NeedsToken, [bool]$NeedsGit)
    if ($null -ne $script:asyncHandle) { return }
    $token = $script:tokenBox.Text
    if ($NeedsToken -and [string]::IsNullOrWhiteSpace($token)) {
        [System.Windows.Forms.MessageBox]::Show('Cole ou salve um token GitHub de leitura antes desta operação.', 'Token necessário') | Out-Null
        return
    }
    try { $configPath = Write-GameArchiveConfig } catch {
        [System.Windows.Forms.MessageBox]::Show("Não foi possível preparar a pasta de saída: $($_.Exception.Message)", 'Pasta de saída') | Out-Null
        return
    }
    $arguments = Get-ActionArguments -Action $Action -NeedsGit $NeedsGit -ConfigPath $configPath
    $exportArguments = $arguments
    if ($Action -notlike 'search --limit 100000*') {
        $exportCli = 'cargo run -- --config /archive/.gamearchive-gui.toml search --limit 100000 --export /archive/exports/gui-projects.json'
        $exportArguments = (Get-ArchiveDockerPrefix -ConfigPath $configPath) + $exportCli
    }
    $script:logBox.Clear()
    $script:logBox.AppendText("Iniciando: $Action`r`nDestino: $script:outputDirectory`r`n")
    $script:statusLabel.Text = 'Executando no Docker…'
    $script:activityLabel.Text = 'Preparando operação no Docker…'
    $script:progressBar.Visible = $true
    foreach ($item in $script:buttons) { $item.Enabled = $false }
    $script:pauseButton.Enabled = $NeedsGit -and ($Action -like 'archive*' -or $Action -like 'sync*')
    $script:pauseButton.Text = 'Pausar download'
    $script:isPaused = $false
    $script:lastProgressLine = ''
    $jobData = [pscustomobject]@{
        Arguments = $arguments
        ExportArguments = $exportArguments
        Action = $Action
        Token = $token
        OutputDirectory = $script:outputDirectory
        WorkingDirectory = $script:projectRoot
    }
    $workerScript = {
        param($job)
        function Invoke-DockerProcess {
            param([string]$Arguments, [string]$Token)
            $start = New-Object System.Diagnostics.ProcessStartInfo
            $start.FileName = 'docker.exe'
            $start.Arguments = $Arguments
            $start.WorkingDirectory = $job.WorkingDirectory
            $start.UseShellExecute = $false
            $start.CreateNoWindow = $true
            $start.RedirectStandardOutput = $true
            $start.RedirectStandardError = $true
            if (-not [string]::IsNullOrEmpty($Token)) { $start.EnvironmentVariables['GITHUB_TOKEN'] = $Token }
            $process = New-Object System.Diagnostics.Process
            $process.StartInfo = $start
            if (-not $process.Start()) { throw 'Não foi possível iniciar Docker.' }
            $stdout = $process.StandardOutput.ReadToEndAsync()
            $stderr = $process.StandardError.ReadToEndAsync()
            $process.WaitForExit()
            return [pscustomobject]@{ ExitCode = $process.ExitCode; Stdout = $stdout.Result; Stderr = $stderr.Result }
        }
        function Get-DirectoryBytes {
            param([string]$Path)
            [int64]$bytes = 0
            if (Test-Path -LiteralPath $Path) {
                try {
                    foreach ($file in [System.IO.Directory]::EnumerateFiles($Path, '*', [System.IO.SearchOption]::AllDirectories)) {
                        try { $bytes += (New-Object System.IO.FileInfo($file)).Length } catch { }
                    }
                } catch { }
            }
            return $bytes
        }
        $main = Invoke-DockerProcess -Arguments $job.Arguments -Token $job.Token
        if ($job.ExportArguments -eq $job.Arguments) {
            $refresh = $main
        } else {
            $refresh = Invoke-DockerProcess -Arguments $job.ExportArguments -Token $job.Token
        }
        $exportPath = Join-Path $job.OutputDirectory 'exports\gui-projects.json'
        $json = ''
        if (Test-Path -LiteralPath $exportPath) { $json = [System.IO.File]::ReadAllText($exportPath) }
        $bytes = Get-DirectoryBytes -Path $job.OutputDirectory
        [pscustomobject]@{
            ExitCode = $main.ExitCode
            Stdout = $main.Stdout
            Stderr = $main.Stderr
            RefreshExitCode = $refresh.ExitCode
            RefreshStdout = $refresh.Stdout
            RefreshStderr = $refresh.Stderr
            Json = $json
            Bytes = $bytes
            Action = $job.Action
            Token = $job.Token
        }
    }
    try {
        $script:runspace = [System.Management.Automation.Runspaces.RunspaceFactory]::CreateRunspace()
        $script:runspace.Open()
        $script:powershell = [System.Management.Automation.PowerShell]::Create()
        $script:powershell.Runspace = $script:runspace
        [void]$script:powershell.AddScript($workerScript.ToString()).AddArgument($jobData)
        $script:asyncHandle = $script:powershell.BeginInvoke()
    } catch {
        if ($script:powershell) { $script:powershell.Dispose(); $script:powershell = $null }
        if ($script:runspace) { $script:runspace.Close(); $script:runspace.Dispose(); $script:runspace = $null }
        $script:asyncHandle = $null
        $script:progressBar.Visible = $false
        $script:pauseButton.Enabled = $false
        foreach ($item in $script:buttons) { $item.Enabled = $true }
        $script:statusLabel.Text = 'Falha ao iniciar o processo em segundo plano.'
        $script:logBox.AppendText("Falha ao iniciar Runspace: $($_.Exception.Message)`r`n")
    }
}

function Complete-GameArchiveAction {
    param($Result, [string]$Failure)
    $script:progressBar.Visible = $false
    $script:pauseButton.Enabled = $false
    $script:pauseButton.Text = 'Pausar download'
    $script:isPaused = $false
    if (-not [string]::IsNullOrWhiteSpace($Failure)) {
        $script:logBox.AppendText("`r`nFalha ao executar: $Failure`r`n")
        $script:statusLabel.Text = 'Falha'
        $script:activityLabel.Text = 'Falha na operação; veja o log.'
    } else {
        $output = ($result.Stdout + "`r`n" + $result.Stderr).Trim()
        if (-not [string]::IsNullOrEmpty($result.Token)) { $output = $output.Replace($result.Token, '[TOKEN OCULTO]') }
        if ($result.RefreshExitCode -ne 0) { $output += "`r`nFalha ao atualizar a lista: $($result.RefreshStderr)" }
        if ([string]::IsNullOrWhiteSpace($output)) { $output = '(sem saída)' }
        $script:logBox.AppendText($output + "`r`n")
        if (-not [string]::IsNullOrWhiteSpace($result.Json)) {
            try {
                Import-ProjectsJson -Json $result.Json
            } catch {
                $script:logBox.AppendText("Falha ao ler exportação de links: $($_.Exception.Message)`r`n")
            }
        }
        $script:metricLabels['Espaço ocupado'].Text = 'Espaço ocupado: ' + (Format-Bytes -Bytes $result.Bytes)
        if ($result.ExitCode -eq 0) {
            $script:statusLabel.Text = "Concluído: $($result.Action)"
            $script:activityLabel.Text = 'Operação concluída.'
        } else {
            $script:statusLabel.Text = "Com erro (código $($result.ExitCode)): $($result.Action)"
            $script:activityLabel.Text = 'Operação terminou com erro; veja o log.'
        }
    }
    foreach ($item in $script:buttons) { $item.Enabled = $true }
}

Add-GameArchiveButton -Text 'Importar catálogos' -X 20 -Action 'discover --no-search' -NeedsToken $true -NeedsGit $false
Add-GameArchiveButton -Text 'Descobrir + pesquisar' -X 243 -Action 'discover' -NeedsToken $true -NeedsGit $false
Add-GameArchiveButton -Text 'Prévia sem clonar' -X 466 -Action 'plan --dry-run --limit 100' -NeedsToken $false -NeedsGit $false
Add-GameArchiveButton -Text 'Baixar todos públicos' -X 689 -Action 'archive --all-public --jobs 1' -NeedsToken $true -NeedsGit $true
Add-GameArchiveButton -Text 'Atualizar links' -X 912 -Action 'search --limit 100000 --export /archive/exports/gui-projects.json' -NeedsToken $false -NeedsGit $false

$script:pauseButton = New-Object System.Windows.Forms.Button
$script:pauseButton.Text = 'Pausar download'
$script:pauseButton.Location = New-Object System.Drawing.Point(20, 254)
$script:pauseButton.Size = New-Object System.Drawing.Size(210, 32)
$script:pauseButton.Enabled = $false
$form.Controls.Add($script:pauseButton)

$reportButton = New-Object System.Windows.Forms.Button
$reportButton.Text = 'Relatório do acervo'
$reportButton.Location = New-Object System.Drawing.Point(243, 254)
$reportButton.Size = New-Object System.Drawing.Size(210, 32)
$reportButtonCommand = Get-Command Start-GameArchiveAction
$reportButton.Add_Click({ & $reportButtonCommand -Action 'report --format json' -NeedsToken $false -NeedsGit $false })
$form.Controls.Add($reportButton)
$script:buttons += $reportButton

$forgetTokenButton = New-Object System.Windows.Forms.Button
$forgetTokenButton.Text = 'Apagar token salvo'
$forgetTokenButton.Location = New-Object System.Drawing.Point(466, 254)
$forgetTokenButton.Size = New-Object System.Drawing.Size(210, 32)
$forgetTokenCommand = Get-Command Remove-SavedGitHubToken
$forgetTokenButton.Add_Click({ & $forgetTokenCommand })
$form.Controls.Add($forgetTokenButton)

$script:activityLabel = $script:metricLabels['Atividade atual']
$script:activityLabel.Text = 'Atividade atual: ocioso'

$script:progressBar = New-Object System.Windows.Forms.ProgressBar
$script:progressBar.Location = New-Object System.Drawing.Point(690, 257)
$script:progressBar.Size = New-Object System.Drawing.Size(445, 23)
$script:progressBar.Style = 'Marquee'
$script:progressBar.MarqueeAnimationSpeed = 25
$script:progressBar.Visible = $false
$script:progressBar.Anchor = 'Top, Left, Right'
$form.Controls.Add($script:progressBar)

$script:grid = New-Object System.Windows.Forms.DataGridView
$script:grid.Location = New-Object System.Drawing.Point(20, 293)
$script:grid.Size = New-Object System.Drawing.Size(1115, 385)
$script:grid.Anchor = 'Top, Bottom, Left, Right'
$script:grid.ReadOnly = $true
$script:grid.AllowUserToAddRows = $false
$script:grid.AllowUserToDeleteRows = $false
$script:grid.AutoGenerateColumns = $false
$script:grid.AutoSizeColumnsMode = 'Fill'
$script:grid.SelectionMode = 'FullRowSelect'
$script:grid.MultiSelect = $false
$script:grid.RowHeadersVisible = $false
$form.Controls.Add($script:grid)

$script:projectTable = New-Object System.Data.DataTable
[void]$script:projectTable.Columns.Add('Title', [string])
[void]$script:projectTable.Columns.Add('Url', [string])
[void]$script:projectTable.Columns.Add('State', [string])
[void]$script:projectTable.Columns.Add('License', [string])
[void]$script:projectTable.Columns.Add('Types', [string])
$titleColumn = New-Object System.Windows.Forms.DataGridViewTextBoxColumn
$titleColumn.Name = 'Title'
$titleColumn.HeaderText = 'Projeto'
$titleColumn.DataPropertyName = 'Title'
$titleColumn.FillWeight = 160
[void]$script:grid.Columns.Add($titleColumn)
$urlColumn = New-Object System.Windows.Forms.DataGridViewLinkColumn
$urlColumn.Name = 'Url'
$urlColumn.HeaderText = 'Link do repositório'
$urlColumn.DataPropertyName = 'Url'
$urlColumn.FillWeight = 190
$urlColumn.TrackVisitedState = $false
[void]$script:grid.Columns.Add($urlColumn)
foreach ($columnSpec in @(@('State', 'Estado', 70), @('License', 'Licença', 65), @('Types', 'Tipo', 100))) {
    $column = New-Object System.Windows.Forms.DataGridViewTextBoxColumn
    $column.Name = $columnSpec[0]
    $column.HeaderText = $columnSpec[1]
    $column.DataPropertyName = $columnSpec[0]
    $column.FillWeight = [float]$columnSpec[2]
    [void]$script:grid.Columns.Add($column)
}
$script:grid.DataSource = $script:projectTable
$script:grid.add_CellContentClick({
    param($sender, $eventArgs)
    if ($eventArgs.RowIndex -lt 0 -or $sender.Columns[$eventArgs.ColumnIndex].Name -ne 'Url') { return }
    $url = [string]$sender.Rows[$eventArgs.RowIndex].Cells['Url'].Value
    if ($url -match '^https://') { Start-Process $url }
})

$script:logBox = New-Object System.Windows.Forms.TextBox
$script:logBox.Location = New-Object System.Drawing.Point(20, 686)
$script:logBox.Size = New-Object System.Drawing.Size(1115, 78)
$script:logBox.Multiline = $true
$script:logBox.ReadOnly = $true
$script:logBox.ScrollBars = 'Vertical'
$script:logBox.WordWrap = $false
$script:logBox.Font = New-Object System.Drawing.Font('Consolas', 8.5)
$script:logBox.Anchor = 'Bottom, Left, Right'
$form.Controls.Add($script:logBox)

$script:statusLabel = New-Object System.Windows.Forms.Label
$script:statusLabel.Text = 'Pronto'
$script:statusLabel.Location = New-Object System.Drawing.Point(20, 770)
$script:statusLabel.Size = New-Object System.Drawing.Size(1115, 23)
$script:statusLabel.Anchor = 'Bottom, Left, Right'
$form.Controls.Add($script:statusLabel)

$saveTokenButtonCommand = Get-Command Save-GitHubToken
$saveTokenButton.Add_Click({
    try { & $saveTokenButtonCommand } catch {
        [System.Windows.Forms.MessageBox]::Show("Falha ao salvar o token protegido: $($_.Exception.Message)", 'Falha ao salvar') | Out-Null
    }
})

$browseButton.Add_Click({
    $dialog = New-Object System.Windows.Forms.FolderBrowserDialog
    $dialog.Description = 'Escolha onde o GameArchive guardará o banco, os espelhos e os exports.'
    $dialog.ShowNewFolderButton = $true
    $dialog.SelectedPath = $script:outputDirectory
    if ($dialog.ShowDialog() -eq [System.Windows.Forms.DialogResult]::OK) {
        Set-OutputDirectory -Path $dialog.SelectedPath
        $script:statusLabel.Text = 'Pasta de saída alterada; as próximas operações usarão esse destino.'
    }
    $dialog.Dispose()
})

$script:pauseButton.Add_Click({
    if ($null -eq $script:asyncHandle) { return }
    if ($script:isPaused) {
        & docker.exe unpause $script:containerName | Out-Null
        if ($LASTEXITCODE -eq 0) {
            $script:isPaused = $false
            $script:pauseButton.Text = 'Pausar download'
            $script:activityLabel.Text = 'Download retomado.'
        }
    } else {
        & docker.exe pause $script:containerName | Out-Null
        if ($LASTEXITCODE -eq 0) {
            $script:isPaused = $true
            $script:pauseButton.Text = 'Retomar download'
            $script:activityLabel.Text = 'Download pausado pelo usuário.'
        } else {
            $script:statusLabel.Text = 'Ainda não há container de download para pausar.'
        }
    }
})

$script:activityTimer = New-Object System.Windows.Forms.Timer
$script:activityTimer.Interval = 2500
$script:activityTimer.Add_Tick({
    if ($null -ne $script:asyncHandle) {
        try {
            $lines = @(& docker.exe logs --tail 80 $script:containerName 2>$null)
            foreach ($line in $lines) {
                if ($line -notmatch 'GAMEARCHIVE_PROGRESS (\{.*\})') { continue }
                if ($line -eq $script:lastProgressLine) { continue }
                $script:lastProgressLine = $line
                try {
                    $progress = $Matches[1] | ConvertFrom-Json
                    if ($progress.event -eq 'download_started') {
                        $script:activityLabel.Text = 'Baixando: ' + $progress.title
                        $script:statusLabel.Text = 'Espelhando ' + $progress.url
                        $script:logBox.AppendText("Baixando $($progress.title): $($progress.url)`r`n")
                    } elseif ($progress.event -eq 'download_complete') {
                        $script:activityLabel.Text = 'Concluído: ' + $progress.url
                    } elseif ($progress.event -eq 'download_failed') {
                        $script:activityLabel.Text = 'Falha ao baixar: ' + $progress.url
                        $script:logBox.AppendText("Falha no clone: $($progress.url)`r`n")
                    }
                } catch { }
            }
        } catch { }

        if ($script:asyncHandle.IsCompleted) {
            $result = $null
            $failure = ''
            try {
                $completedOutput = $script:powershell.EndInvoke($script:asyncHandle)
                if ($completedOutput.Count -gt 0) { $result = $completedOutput[$completedOutput.Count - 1] }
                if ($script:powershell.Streams.Error.Count -gt 0 -and $null -eq $result) {
                    $failure = ($script:powershell.Streams.Error | ForEach-Object { $_.ToString() }) -join "`r`n"
                }
            } catch {
                $failure = $_.Exception.GetBaseException().Message
            } finally {
                if ($script:powershell) { $script:powershell.Dispose(); $script:powershell = $null }
                if ($script:runspace) { $script:runspace.Close(); $script:runspace.Dispose(); $script:runspace = $null }
                $script:asyncHandle = $null
            }
            if ($null -eq $result -and [string]::IsNullOrWhiteSpace($failure)) {
                $failure = 'O processo em segundo plano terminou sem retornar resultado.'
            }
            Complete-GameArchiveAction -Result $result -Failure $failure
        }
    }
})
$script:activityTimer.Start()

if (Test-Path -LiteralPath $script:settingsPath) {
    try {
        $savedSettings = Get-Content -Raw -LiteralPath $script:settingsPath | ConvertFrom-Json
        if ($savedSettings.outputDirectory -and (Test-Path -LiteralPath $savedSettings.outputDirectory)) {
            Set-OutputDirectory -Path $savedSettings.outputDirectory
        }
    } catch { }
}
if (-not $script:destinationBox.Text) { Set-OutputDirectory -Path $script:outputDirectory }
try {
    $cachedExport = Join-Path $script:outputDirectory 'exports\gui-projects.json'
    if (Test-Path -LiteralPath $cachedExport) {
        Import-ProjectsJson -Json ([System.IO.File]::ReadAllText($cachedExport))
    }
} catch { $script:statusLabel.Text = 'A exportação anterior está incompleta; use Atualizar links.' }
Load-GitHubToken
$initialRefreshCommand = Get-Command Start-GameArchiveAction
$form.Add_Shown({
    & $initialRefreshCommand -Action 'search --limit 100000 --export /archive/exports/gui-projects.json' -NeedsToken $false -NeedsGit $false
}.GetNewClosure())

$form.Add_FormClosing({
    param($sender, $eventArgs)
    if ($null -ne $script:asyncHandle) {
        [System.Windows.Forms.MessageBox]::Show('Aguarde a operação no Docker terminar antes de fechar. Use pausar/retomar para controlar um espelhamento.', 'GameArchive') | Out-Null
        $eventArgs.Cancel = $true
    } else {
        $script:activityTimer.Stop()
        $script:tokenBox.Clear()
    }
})

[void]$form.ShowDialog()
