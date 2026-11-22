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
const DEBOUNCE_MS = 500;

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

function activate(context) {
    const ipcDir = process.env.VSCODIUM_IPC_DIR || '';
    const capturedEpoch = readCapturedEpoch(ipcDir);
    let debounceTimer = null;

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

    flushNow();

    if (vscode.workspace && typeof vscode.workspace.onDidChangeWorkspaceFolders === 'function') {
        context.subscriptions.push(
            vscode.workspace.onDidChangeWorkspaceFolders(() => {
                scheduleFlush();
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
            if (debounceTimer) {
                clearTimeout(debounceTimer);
                debounceTimer = null;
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
    writeActiveFolderReport
};
