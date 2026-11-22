const vscode = require('vscode');
const fs = require('fs');
const path = require('path');

const LAST_DEVICE_FOLDER_KEY = 'vscodium.lastDeviceFolder';
const LAST_DEVICE_FOLDER_FILE = 'last-device-folder.txt';
let activeRequestInFlight = false;

function isExistingDirectory(candidatePath, fsModule = fs) {
    if (typeof candidatePath !== 'string' || candidatePath.trim().length === 0) {
        return false;
    }
    try {
        return fsModule.existsSync(candidatePath) && fsModule.statSync(candidatePath).isDirectory();
    } catch (_) {
        return false;
    }
}

function readPersistedDeviceFolder(context, ipcDir, fsModule = fs, pathModule = path) {
    const fromState = context && context.globalState && typeof context.globalState.get === 'function'
        ? context.globalState.get(LAST_DEVICE_FOLDER_KEY)
        : undefined;
    if (isExistingDirectory(fromState, fsModule)) {
        return fromState;
    }

    if (ipcDir) {
        try {
            const stateFile = pathModule.join(ipcDir, LAST_DEVICE_FOLDER_FILE);
            if (fsModule.existsSync(stateFile)) {
                const raw = fsModule.readFileSync(stateFile, 'utf8').trim();
                if (isExistingDirectory(raw, fsModule)) {
                    return raw;
                }
            }
        } catch (_) {}
    }
    return undefined;
}

function resolveDialogDefaultPath(context, ipcDir, storageRootPath, fsModule = fs, pathModule = path) {
    const remembered = readPersistedDeviceFolder(context, ipcDir, fsModule, pathModule);
    if (remembered) {
        return remembered;
    }
    if (typeof storageRootPath === 'string' && storageRootPath.trim().length > 0) {
        return storageRootPath;
    }
    return undefined;
}

async function rememberDeviceFolder(context, ipcDir, folderPath, fsModule = fs, pathModule = path) {
    if (typeof folderPath !== 'string' || folderPath.trim().length === 0) {
        return;
    }
    try {
        if (context && context.globalState && typeof context.globalState.update === 'function') {
            await context.globalState.update(LAST_DEVICE_FOLDER_KEY, folderPath);
        }
    } catch (_) {}

    if (ipcDir) {
        try {
            const stateFile = pathModule.join(ipcDir, LAST_DEVICE_FOLDER_FILE);
            const tmpFile = pathModule.join(ipcDir, `${LAST_DEVICE_FOLDER_FILE}.tmp`);
            fsModule.writeFileSync(tmpFile, folderPath, 'utf8');
            fsModule.renameSync(tmpFile, stateFile);
        } catch (_) {}
    }
}

function activate(context) {
    const appWorkspaceDir = process.env.VSCODIUM_APP_WORKSPACE_DIR || '';
    const ipcDir = process.env.VSCODIUM_IPC_DIR || '';

    async function handleOpenFolder() {
        const title = 'Where is the folder?';
        const detail = 'Browse internal shared storage, Download, or SD card folders on the device, or stay in private app storage.';

        const choice = await vscode.window.showInformationMessage(
            title,
            { modal: true, detail },
            'In the app\'s storage',
            'Cancel',
            'On the device'
        );

        if (!choice || choice === 'Cancel') {
            return;
        }

        if (choice === 'In the app\'s storage') {
            const defaultUri = appWorkspaceDir ? vscode.Uri.file(appWorkspaceDir) : undefined;
            const uris = await vscode.window.showOpenDialog({
                canSelectFolders: true,
                canSelectFiles: false,
                canSelectMany: false,
                defaultUri
            });
            if (uris && uris.length > 0) {
                await vscode.commands.executeCommand('vscode.openFolder', uris[0]);
            }
            return;
        }

        if (choice === 'On the device') {
            if (!ipcDir) {
                vscode.window.showErrorMessage('VSCodium IPC directory is not configured.');
                return;
            }

            if (activeRequestInFlight) {
                vscode.window.showWarningMessage('A folder picker request is already in progress.');
                return;
            }

            activeRequestInFlight = true;
            try {
                const reqId = Date.now().toString() + '_' + Math.floor(Math.random() * 100000);
                const reqTmp = path.join(ipcDir, 'pick-folder.req.tmp');
                const reqFile = path.join(ipcDir, 'pick-folder.req');
                const resFile = path.join(ipcDir, 'pick-folder.res');

                try {
                    if (fs.existsSync(resFile)) {
                        fs.unlinkSync(resFile);
                    }
                } catch (_) {}

                fs.writeFileSync(reqTmp, JSON.stringify({ id: reqId }), 'utf8');
                fs.renameSync(reqTmp, reqFile);

                const timeoutMs = 300000;
                const startTime = Date.now();
                let ipcResponse = null;

                while (Date.now() - startTime < timeoutMs) {
                    await new Promise(resolve => setTimeout(resolve, 250));

                    if (fs.existsSync(resFile)) {
                        try {
                            const raw = fs.readFileSync(resFile, 'utf8');
                            const res = JSON.parse(raw);
                            if (res && res.id === reqId) {
                                ipcResponse = res;
                                try {
                                    fs.unlinkSync(resFile);
                                } catch (_) {}
                                break;
                            }
                        } catch (_) {}
                    }
                }

                if (ipcResponse && ipcResponse.mode === 'dialog') {
                    const startPath = resolveDialogDefaultPath(context, ipcDir, ipcResponse.defaultPath);
                    const defaultUri = startPath ? vscode.Uri.file(startPath) : undefined;
                    const uris = await vscode.window.showOpenDialog({
                        canSelectFolders: true,
                        canSelectFiles: false,
                        canSelectMany: false,
                        defaultUri
                    });
                    if (uris && uris.length > 0) {
                        const selectedPath = uris[0].fsPath || uris[0].path;
                        await rememberDeviceFolder(context, ipcDir, selectedPath);
                        await vscode.commands.executeCommand('vscode.openFolder', uris[0]);
                    }
                    return;
                }

                const resolvedPath = ipcResponse ? ipcResponse.path : null;
                if (resolvedPath) {
                    try {
                        const stat = fs.statSync(resolvedPath);
                        if (stat.isDirectory()) {
                            await rememberDeviceFolder(context, ipcDir, resolvedPath);
                            await vscode.commands.executeCommand('vscode.openFolder', vscode.Uri.file(resolvedPath));
                        } else {
                            vscode.window.showErrorMessage(`Selected path is not a directory: ${resolvedPath}`);
                        }
                    } catch (err) {
                        vscode.window.showErrorMessage(`Unable to access selected folder: ${err.message}`);
                    }
                }
            } catch (err) {
                vscode.window.showErrorMessage(`Folder picker error: ${err.message}`);
            } finally {
                activeRequestInFlight = false;
            }
        }
    }

    async function handleReturnToHub() {
        if (!ipcDir) {
            vscode.window.showErrorMessage('VSCodium IPC directory is not configured.');
            return;
        }
        try {
            const reqId = Date.now().toString() + '_hub_' + Math.floor(Math.random() * 100000);
            const reqTmp = path.join(ipcDir, 'pick-folder.req.tmp');
            const reqFile = path.join(ipcDir, 'pick-folder.req');
            const resFile = path.join(ipcDir, 'pick-folder.res');
            try {
                if (fs.existsSync(resFile)) {
                    fs.unlinkSync(resFile);
                }
            } catch (_) {}
            fs.writeFileSync(reqTmp, JSON.stringify({ id: reqId, action: 'returnToHub' }), 'utf8');
            fs.renameSync(reqTmp, reqFile);
        } catch (err) {
            vscode.window.showErrorMessage(`Unable to return to Hub: ${err.message}`);
        }
    }

    const commandIds = [
        'workbench.action.files.openFolder',
        'workbench.action.files.openFolderInNewWindow',
        'workbench.action.files.openFileFolder',
        'workbench.action.files.openFileFolderInNewWindow'
    ];

    for (const id of commandIds) {
        context.subscriptions.push(
            vscode.commands.registerCommand(id, handleOpenFolder)
        );
    }

    context.subscriptions.push(
        vscode.commands.registerCommand('vscodium.returnToHub', handleReturnToHub)
    );
}

function deactivate() {}

module.exports = {
    activate,
    deactivate,
    isExistingDirectory,
    readPersistedDeviceFolder,
    resolveDialogDefaultPath,
    rememberDeviceFolder
};
