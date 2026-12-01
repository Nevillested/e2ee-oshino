import OshinobuCore
import SwiftUI
import UniformTypeIdentifiers

// Перенос переписки — как ui/home/DataTransferDialog.kt: экспорт в файл .oshinobu под паролем
// и импорт из него (ядро — OshinobuCore/Backup). Куда сохранить и откуда взять файл, человек
// выбирает в окне «Файлы»; передаёт файл сам.

struct DataTransferDialog: View {
    private enum Step { case menu, exportPassword, importPassword(URL), working }

    @EnvironmentObject private var model: AppModel
    @State private var step = Step.menu
    @State private var error: String?
    @State private var password = ""
    @State private var confirm = ""
    @State private var exporting: BackupDocument?
    @State private var importing = false

    var body: some View {
        content
            .fileExporter(isPresented: Binding(get: { exporting != nil }, set: { if !$0 { exporting = nil } }),
                          document: exporting, contentType: .data, defaultFilename: fileName) { result in
                exporting = nil
                switch result {
                case .success:
                    model.toasts.show(tr("transfer_exported"))
                    model.popups.dismiss()
                case .failure(let e):
                    fail(e, back: .exportPassword)
                }
            }
            .fileImporter(isPresented: $importing, allowedContentTypes: [.item]) { result in
                if case .success(let url) = result {
                    error = nil
                    password = ""
                    step = .importPassword(url)
                }
            }
    }

    @ViewBuilder private var content: some View {
        switch step {
        case .menu:
            AppDialog(title: "transfer_title", onDismiss: close) {
                VStack(alignment: .leading, spacing: 0) {
                    MutedText("transfer_body")
                    Gap(8)
                    action("transfer_export") {
                        error = nil
                        password = ""
                        confirm = ""
                        step = .exportPassword
                    }
                    action("transfer_import") { importing = true }
                }
            } buttons: {
                DialogButton("common_cancel", action: close)
            }
        case .exportPassword:
            AppDialog(title: "transfer_exportPasswordTitle", onDismiss: close) {
                VStack(alignment: .leading, spacing: 0) {
                    AuthTextField(text: $password, hint: "transfer_passwordHint", kind: .password, contentType: .newPassword)
                    Gap(14)
                    AuthTextField(text: $confirm, hint: "recovery_confirmPasswordHint", kind: .password, contentType: .newPassword)
                    Gap(10)
                    MutedText("transfer_exportPasswordNote", size: 12)
                    ErrorLine(text: error)
                }
            } buttons: {
                DialogButton("common_cancel", action: close)
                DialogButton("transfer_export") { export() }
            }
        case .importPassword(let url):
            AppDialog(title: "transfer_importPasswordTitle", onDismiss: close) {
                VStack(alignment: .leading, spacing: 0) {
                    AuthTextField(text: $password, hint: "transfer_passwordHint", kind: .password, contentType: .password)
                    Gap(10)
                    MutedText("transfer_importNote", size: 12)
                    ErrorLine(text: error)
                }
            } buttons: {
                DialogButton("common_cancel", action: close)
                DialogButton("transfer_import") { importFile(url) }
            }
        case .working:
            // ключ из пароля считается ~секунду, запись — ещё; закрыть окно в это время нельзя
            AppDialog(title: "transfer_title", onDismiss: {}) {
                HStack(spacing: 16) {
                    AppLoadingIndicator(size: 32)
                    Text("transfer_working").foregroundStyle(model.theme.textPrimary)
                }
            } buttons: {
                EmptyView()
            }
        }
    }

    private var fileName: String {
        let f = DateFormatter()
        f.locale = Locale(identifier: "en_US_POSIX")
        f.dateFormat = "yyyy-MM-dd"
        return "oshinobu-\(model.core.session.login ?? "chats")-\(f.string(from: Date())).\(BackupFile.fileExtension)"
    }

    private func action(_ title: LocalizedStringKey, _ run: @escaping () -> Void) -> some View {
        Button(action: run) {
            Text(title).font(.roboto(17)).foregroundStyle(model.theme.primary).frame(maxWidth: .infinity, alignment: .leading).padding(.vertical, 12)
        }
        .buttonStyle(.plain)
    }

    private func close() { model.popups.dismiss() }

    private func export() {
        if password.count < BackupFile.minPasswordLength {
            error = tr("transfer_passwordTooShort")
            return
        }
        if password != confirm {
            error = tr("recovery_passwordsDontMatch")
            return
        }
        error = nil
        step = .working
        let core = model.core, password = password
        Task {
            do {
                let data = try await Task.detached { try core.backup.export(password: password) }.value
                core.logger.log("Backup exported bytes=\(data.count)")
                // окно сохранения — после расчёта: при отмене просто вернёмся к паролю
                step = .exportPassword
                exporting = BackupDocument(data: data)
            } catch {
                fail(error, back: .exportPassword)
            }
        }
    }

    private func importFile(_ url: URL) {
        guard !password.isEmpty else { return }
        error = nil
        step = .working
        let core = model.core, password = password
        Task {
            do {
                let result = try await Task.detached { () async throws -> ChatBackup.ImportResult in
                    let data = try readLimited(url)
                    return try await core.backup.importFile(data, password: password)
                }.value
                core.logger.log("Backup imported chats=\(result.chats) messages=\(result.messages)")
                model.toasts.show(result.messages == 0
                    ? tr("transfer_importedNothing")
                    : String(format: tr("transfer_imported"), result.messages, result.chats))
                model.popups.dismiss()
            } catch {
                fail(error, back: .importPassword(url))
            }
        }
    }

    private func fail(_ e: Error, back: Step) {
        model.core.logger.log("Backup failed: \(type(of: e))")
        error = backupErrorText(e)
        step = back
    }
}

/// Больше файл переноса без медиа не бывает: всё крупнее — не он.
private let maxFileBytes = 512 * 1024 * 1024

/// Файл из «Файлов» — доступ по security-scoped URL.
private func readLimited(_ url: URL) throws -> Data {
    let scoped = url.startAccessingSecurityScopedResource()
    defer { if scoped { url.stopAccessingSecurityScopedResource() } }
    let size = (try? url.resourceValues(forKeys: [.fileSizeKey]).fileSize) ?? 0
    guard size <= maxFileBytes else { throw BackupError.notABackup }
    return try Data(contentsOf: url)
}

private func backupErrorText(_ e: Error) -> String {
    switch e as? BackupError {
    case .notABackup: return tr("transfer_errorNotBackup")
    case .unsupportedVersion: return tr("transfer_errorVersion")
    case .wrongPassword: return tr("transfer_errorPassword")
    case .corrupted: return tr("transfer_errorCorrupted")
    case .wrongAccount(let owner): return String(format: tr("transfer_errorAccount"), owner)
    // нет доступа к файлу, не хватило места и т.п.
    case nil: return tr("transfer_errorFile")
    }
}

/// Готовый файл для окна сохранения.
private struct BackupDocument: FileDocument {
    static var readableContentTypes: [UTType] { [.data] }
    let data: Data

    init(data: Data) { self.data = data }
    init(configuration: ReadConfiguration) throws { data = configuration.file.regularFileContents ?? Data() }
    func fileWrapper(configuration: WriteConfiguration) throws -> FileWrapper { FileWrapper(regularFileWithContents: data) }
}
