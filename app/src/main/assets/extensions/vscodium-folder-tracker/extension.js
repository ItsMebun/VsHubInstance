let vscode = {};
try {
    vscode = require('vscode');
} catch (_) {}
const fs = require('fs');
const path = require('path');

const ACTIVE_FOLDER_FILE = 'active-folder.json';
const SESSION_EPOCH_FILE = 'session-epoch.txt';
const FLUSH_REQ_FILE = 'flush-folder.req';
const FLUSH_ACK_FILE = 'flush-folder.ack';
const INSTALLED_EXTENSIONS_FILE = 'installed-extensions.json';
const DEBOUNCE_MS = 500;
const BUNDLED_HELPER_EXTENSION_IDS = new Set([
    'vscodium.vscodium-open-folder',
    'vscodium.vscodium-folder-tracker',
    'vscodium-mobile.vscodium-mobile-themes'
]);

function readCapturedEpoch(ipcDir, envEpoch = process.env.VSCODIUM_FOLDER_EPOCH, fsModule = fs, pathModule = path) {
    if (ipcDir) {
        try {
            const epochFile = pathModule.join(ipcDir, SESSION_EPOCH_FILE);
            if (fsModule.existsSync(epochFile)) {
                const parsed = parseInt(fsModule.readFileSync(epochFile, 'utf8').trim(), 10);
                if (Number.isInteger(parsed) && parsed >= 0) {
                    return parsed;
                }
            }
        } catch (_) {}
    }
    const fallback = parseInt(String(envEpoch || '0'), 10);
    return Number.isInteger(fallback) && fallback >= 0 ? fallback : 0;
}

function writeAtomicJson(targetFile, payload, fsModule = fs) {
    const tmpFile = `${targetFile}.tmp`;
    fsModule.writeFileSync(tmpFile, JSON.stringify(payload), 'utf8');
    try {
        fsModule.renameSync(tmpFile, targetFile);
    } catch (_) {
        fsModule.copyFileSync(tmpFile, targetFile);
        try { fsModule.unlinkSync(tmpFile); } catch (__) {}
    }
}

function resolveWorkspaceTarget(vscodeApi = vscode, fsModule = fs) {
    try {
        const workspace = vscodeApi && vscodeApi.workspace;
        if (!workspace) {
            return { ignore: false, value: null };
        }

        const wsFile = workspace.workspaceFile;
        if (wsFile) {
            if (wsFile.scheme === 'untitled') {
                return { ignore: true, reason: 'untitled-workspace' };
            }
            const rawFile = wsFile.fsPath || wsFile.path;
            if (typeof rawFile === 'string' && rawFile.startsWith('/')) {
                try {
                    const realFile = fsModule.realpathSync(rawFile);
                    if (fsModule.statSync(realFile).isFile()) {
                        return {
                            ignore: false,
                            value: { path: realFile, kind: 'workspaceFile' }
                        };
                    }
                } catch (_) {}
            }
            return { ignore: true, reason: 'unreadable-workspace-file' };
        }

        const folders = workspace.workspaceFolders;
        if (Array.isArray(folders) && folders.length > 0 && folders[0] && folders[0].uri) {
            const uri = folders[0].uri;
            const rawDir = uri.fsPath || uri.path;
            if (typeof rawDir === 'string' && rawDir.startsWith('/')) {
                try {
                    const realDir = fsModule.realpathSync(rawDir);
                    if (fsModule.statSync(realDir).isDirectory()) {
                        return {
                            ignore: false,
                            value: { path: realDir, kind: 'folder' }
                        };
                    }
                } catch (_) {}
            }
            return { ignore: true, reason: 'unreadable-folder' };
        }

        return { ignore: false, value: null };
    } catch (err) {
        return { ignore: true, reason: err && err.message ? err.message : 'workspace-inspect-error' };
    }
}

function writeActiveFolderReport(ipcDir, capturedEpoch, vscodeApi = vscode, fsModule = fs, pathModule = path) {
    if (!ipcDir) return { written: false, ignored: true };
    const resolved = resolveWorkspaceTarget(vscodeApi, fsModule);
    if (resolved.ignore) {
        console.log(`[vscodium-folder-tracker] Ignoring workspace update (${resolved.reason})`);
        return { written: false, ignored: true, reason: resolved.reason };
    }

    const stateFile = pathModule.join(ipcDir, ACTIVE_FOLDER_FILE);
    const payload = resolved.value
        ? {
            path: resolved.value.path,
            kind: resolved.value.kind,
            epoch: capturedEpoch,
            updatedAt: Date.now()
        }
        : {
            path: null,
            kind: null,
            epoch: capturedEpoch,
            updatedAt: Date.now()
        };

    try {
        if (!fsModule.existsSync(ipcDir)) {
            fsModule.mkdirSync(ipcDir, { recursive: true });
        }
        writeAtomicJson(stateFile, payload, fsModule);
        return { written: true, payload };
    } catch (err) {
        console.warn('[vscodium-folder-tracker] Failed to write active-folder.json:', err);
        return { written: false, error: err && err.message ? err.message : 'write-error' };
    }
}

const IGNORED_SYNC_DIRS = new Set([
    '.git', 'node_modules', '.venv', 'venv', '__pycache__', '.pytest_cache',
    '.mypy_cache', '.next', 'dist', 'build', '.cache', '.gradle'
]);
const SYNC_MAX_DEPTH = 4;
const SYNC_MAX_ENTRIES = 1500;
const SYNC_MAX_FILE_BYTES = 2 * 1024 * 1024;
const SYNC_INTERVAL_MS = 1500;

function computeWorkspaceSignature(folders, fsModule = fs, pathModule = path) {
    if (!Array.isArray(folders) || folders.length === 0) return '';
    const parts = [];
    let count = 0;

    function walk(dirPath, depth) {
        if (depth > SYNC_MAX_DEPTH || count >= SYNC_MAX_ENTRIES) return;
        let entries;
        try {
            entries = fsModule.readdirSync(dirPath, { withFileTypes: true });
        } catch (_) {
            return;
        }
        entries.sort((a, b) => (a.name < b.name ? -1 : a.name > b.name ? 1 : 0));
        for (let i = 0; i < entries.length && count < SYNC_MAX_ENTRIES; i++) {
            const ent = entries[i];
            if (!ent || !ent.name || IGNORED_SYNC_DIRS.has(ent.name)) continue;
            const fullPath = pathModule.join(dirPath, ent.name);
            count++;
            if (ent.isDirectory()) {
                let dm = 0;
                try { dm = Math.round(fsModule.statSync(fullPath).mtimeMs || 0); } catch (_) {}
                parts.push(`D:${fullPath}:${dm}`);
                walk(fullPath, depth + 1);
            } else {
                try {
                    const st = fsModule.statSync(fullPath);
                    parts.push(`F:${fullPath}:${Math.round(st.mtimeMs || 0)}:${st.size || 0}`);
                } catch (_) {
                    parts.push(`F:${fullPath}`);
                }
            }
        }
    }

    for (const folder of folders) {
        const uri = folder && folder.uri;
        const dirPath = uri && (uri.fsPath || uri.path);
        if (typeof dirPath === 'string' && dirPath.startsWith('/')) {
            walk(dirPath, 0);
        }
    }
    return parts.join('\n');
}

async function syncWorkspaceFilesFromDisk(vscodeApi = vscode, fsModule = fs, pathModule = path, syncState = {}) {
    if (!vscodeApi || !vscodeApi.workspace || !vscodeApi.commands) return { explorerRefreshed: false, revertedCount: 0 };
    if (syncState.inFlight) return { explorerRefreshed: false, revertedCount: 0 };
    syncState.inFlight = true;
    let explorerRefreshed = false;
    let revertedCount = 0;
    try {
        const folders = vscodeApi.workspace.workspaceFolders;
        const nextSig = computeWorkspaceSignature(folders, fsModule, pathModule);
        if (syncState.lastTreeSig === undefined) {
            syncState.lastTreeSig = nextSig;
        } else if (nextSig !== syncState.lastTreeSig) {
            // Do not call the built-in Explorer refresh command here: VSCodium implements it as
            // viewsService.openView(explorer) + refresh, which steals focus from AI agent sidebars.
            // ServerProcess passes --file-watcher-polling=1000 so Explorer updates silently.
            syncState.lastTreeSig = nextSig;
            explorerRefreshed = true;
        }

        if (!syncState.docMeta) syncState.docMeta = new Map();
        const docs = Array.isArray(vscodeApi.workspace.textDocuments) ? vscodeApi.workspace.textDocuments : [];
        const activeEditor = vscodeApi.window && vscodeApi.window.activeTextEditor;
        const activeUriStr = activeEditor && activeEditor.document && activeEditor.document.uri
            ? activeEditor.document.uri.toString()
            : null;
        const seenKeys = new Set();

        for (const doc of docs) {
            if (!doc || !doc.uri || doc.uri.scheme !== 'file' || doc.isDirty) continue;
            const fsPath = doc.uri.fsPath || doc.uri.path;
            if (!fsPath || typeof doc.getText !== 'function') continue;
            const key = doc.uri.toString();
            seenKeys.add(key);

            let st;
            try {
                st = fsModule.statSync(fsPath);
            } catch (_) {
                syncState.docMeta.delete(key);
                continue;
            }
            if (!st.isFile() || st.size > SYNC_MAX_FILE_BYTES) continue;

            const prev = syncState.docMeta.get(key);
            const changedStat = !prev || prev.mtimeMs !== st.mtimeMs || prev.size !== st.size;
            if (!changedStat) continue;

            let diskText;
            try {
                diskText = fsModule.readFileSync(fsPath, 'utf8');
            } catch (_) {
                continue;
            }
            if (diskText === doc.getText()) {
                syncState.docMeta.set(key, { mtimeMs: st.mtimeMs, size: st.size });
                continue;
            }

            if (activeUriStr === key) {
                try {
                    await vscodeApi.commands.executeCommand('workbench.action.files.revert');
                    revertedCount++;
                } catch (_) {}
                syncState.docMeta.set(key, { mtimeMs: st.mtimeMs, size: st.size });
            }
            // Leave background/inactive documents unmarked in docMeta so when the user switches
            // to that tab (onDidChangeActiveTextEditor), it reverts cleanly without stealing
            // focus away from an active webview editor (e.g. Kilo Code) or sidebar chat input.
        }

        for (const k of Array.from(syncState.docMeta.keys())) {
            if (!seenKeys.has(k)) syncState.docMeta.delete(k);
        }
    } catch (_) {
    } finally {
        syncState.inFlight = false;
    }
    return { explorerRefreshed, revertedCount };
}

function collectInstalledExtensions(vscodeApi = vscode) {
    const out = [];
    const seen = new Set();
    try {
        const all = vscodeApi && vscodeApi.extensions && Array.isArray(vscodeApi.extensions.all)
            ? vscodeApi.extensions.all
            : [];
        for (const ext of all) {
            if (!ext || typeof ext.id !== 'string') continue;
            const id = ext.id.trim();
            if (!id) continue;
            const pkg = ext.packageJSON && typeof ext.packageJSON === 'object' ? ext.packageJSON : null;
            if (pkg && pkg.isBuiltin === true) continue;
            const lower = id.toLowerCase();
            if (BUNDLED_HELPER_EXTENSION_IDS.has(lower)) continue;
            if (seen.has(lower)) continue;
            seen.add(lower);
            const displayName = pkg && typeof pkg.displayName === 'string' && pkg.displayName.trim()
                ? pkg.displayName.trim()
                : (pkg && typeof pkg.name === 'string' && pkg.name.trim() ? pkg.name.trim() : id);
            const version = pkg && typeof pkg.version === 'string' ? pkg.version.trim() : '';
            out.push({ id, name: displayName, version });
        }
    } catch (_) {}
    return out;
}

function writeInstalledExtensionsReport(ipcDir, vscodeApi = vscode, fsModule = fs, pathModule = path) {
    if (!ipcDir) return { written: false, ignored: true };
    const stateFile = pathModule.join(ipcDir, INSTALLED_EXTENSIONS_FILE);
    const payload = {
        updatedAt: Date.now(),
        extensions: collectInstalledExtensions(vscodeApi)
    };
    try {
        if (!fsModule.existsSync(ipcDir)) {
            fsModule.mkdirSync(ipcDir, { recursive: true });
        }
        writeAtomicJson(stateFile, payload, fsModule);
        return { written: true, payload };
    } catch (err) {
        console.warn('[vscodium-folder-tracker] Failed to write installed-extensions.json:', err);
        return { written: false, error: err && err.message ? err.message : 'write-error' };
    }
}

function activate(context) {
    const ipcDir = process.env.VSCODIUM_IPC_DIR || '';
    const capturedEpoch = readCapturedEpoch(ipcDir);
    const syncState = { lastTreeSig: undefined, docMeta: new Map(), inFlight: false };
    let debounceTimer = null;
    let extDebounceTimer = null;
    let fileSyncTimer = null;
    let disposed = false;

    function flushNow() {
        if (debounceTimer) {
            clearTimeout(debounceTimer);
            debounceTimer = null;
        }
        return writeActiveFolderReport(ipcDir, capturedEpoch, vscode, fs, path);
    }

    function scheduleFlush() {
        if (debounceTimer) {
            clearTimeout(debounceTimer);
        }
        debounceTimer = setTimeout(() => {
            debounceTimer = null;
            writeActiveFolderReport(ipcDir, capturedEpoch, vscode, fs, path);
        }, DEBOUNCE_MS);
    }

    function scheduleExtensionsReport() {
        if (extDebounceTimer) {
            clearTimeout(extDebounceTimer);
        }
        extDebounceTimer = setTimeout(() => {
            extDebounceTimer = null;
            writeInstalledExtensionsReport(ipcDir, vscode, fs, path);
        }, 150);
    }

    function scheduleFileSyncLoop() {
        if (disposed) return;
        fileSyncTimer = setTimeout(async () => {
            if (disposed) return;
            await syncWorkspaceFilesFromDisk(vscode, fs, path, syncState);
            scheduleFileSyncLoop();
        }, SYNC_INTERVAL_MS);
        if (fileSyncTimer.unref) fileSyncTimer.unref();
    }

    flushNow();
    writeInstalledExtensionsReport(ipcDir, vscode, fs, path);
    syncWorkspaceFilesFromDisk(vscode, fs, path, syncState);
    scheduleFileSyncLoop();

    if (vscode.extensions && typeof vscode.extensions.onDidChange === 'function') {
        context.subscriptions.push(
            vscode.extensions.onDidChange(() => {
                scheduleExtensionsReport();
            })
        );
    }

    if (vscode.workspace && typeof vscode.workspace.onDidChangeWorkspaceFolders === 'function') {
        context.subscriptions.push(
            vscode.workspace.onDidChangeWorkspaceFolders(() => {
                syncState.lastTreeSig = undefined;
                scheduleFlush();
                syncWorkspaceFilesFromDisk(vscode, fs, path, syncState);
            })
        );
    }

    if (vscode.window && typeof vscode.window.onDidChangeActiveTextEditor === 'function') {
        context.subscriptions.push(
            vscode.window.onDidChangeActiveTextEditor(() => {
                syncWorkspaceFilesFromDisk(vscode, fs, path, syncState);
            })
        );
    }

    if (vscode.window && typeof vscode.window.onDidChangeWindowState === 'function') {
        context.subscriptions.push(
            vscode.window.onDidChangeWindowState((e) => {
                if (e && e.focused) {
                    syncWorkspaceFilesFromDisk(vscode, fs, path, syncState);
                }
            })
        );
    }

    function processFlushRequest() {
        if (!ipcDir) return;
        const reqFile = path.join(ipcDir, FLUSH_REQ_FILE);
        if (!fs.existsSync(reqFile)) return;
        let reqId = '';
        try {
            const raw = fs.readFileSync(reqFile, 'utf8');
            const parsed = JSON.parse(raw);
            reqId = parsed && typeof parsed.id === 'string' ? parsed.id : '';
            try { fs.unlinkSync(reqFile); } catch (_) {}
        } catch (_) {
            return;
        }
        flushNow();
        writeInstalledExtensionsReport(ipcDir, vscode, fs, path);
        if (reqId) {
            try {
                writeAtomicJson(path.join(ipcDir, FLUSH_ACK_FILE), { id: reqId, writtenAt: Date.now() }, fs);
            } catch (_) {}
        }
    }

    let watcher = null;
    let pollInterval = null;
    if (ipcDir) {
        try {
            watcher = fs.watch(ipcDir, (_eventType, filename) => {
                if (filename === FLUSH_REQ_FILE) {
                    processFlushRequest();
                }
            });
        } catch (_) {}
        pollInterval = setInterval(processFlushRequest, 120);
        if (pollInterval.unref) pollInterval.unref();
    }

    context.subscriptions.push({
        dispose() {
            disposed = true;
            if (debounceTimer) {
                clearTimeout(debounceTimer);
                debounceTimer = null;
            }
            if (extDebounceTimer) {
                clearTimeout(extDebounceTimer);
                extDebounceTimer = null;
            }
            if (fileSyncTimer) {
                clearTimeout(fileSyncTimer);
                fileSyncTimer = null;
            }
            if (watcher) {
                try { watcher.close(); } catch (_) {}
                watcher = null;
            }
            if (pollInterval) {
                clearInterval(pollInterval);
                pollInterval = null;
            }
        }
    });
}

function deactivate() {}

module.exports = {
    activate,
    deactivate,
    readCapturedEpoch,
    resolveWorkspaceTarget,
    writeActiveFolderReport,
    collectInstalledExtensions,
    writeInstalledExtensionsReport,
    computeWorkspaceSignature,
    syncWorkspaceFilesFromDisk
};
