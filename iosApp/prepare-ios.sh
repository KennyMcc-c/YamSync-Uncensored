#!/bin/sh
set -eu

IOS_DIR=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
VENDOR_DIR="$IOS_DIR/Vendor"
ARCHIVE="$VENDOR_DIR/LibTorrent.tar.gz"
TARGET_DIR="$VENDOR_DIR/LibTorrent"

if [ ! -f "$ARCHIVE" ]; then
    echo "Не найден архив $ARCHIVE" >&2
    exit 1
fi

verify_package() {
    package_dir=$1
    [ -f "$package_dir/Package.swift" ] || return 1
    [ "$(find "$package_dir" -type f ! -path '*/Sources/LibTorrent/include/module.modulemap' | wc -l | tr -d ' ')" = "526" ] || return 1
    root_headers=0
    for header in "$package_dir/Sources/LibTorrent/include/libtorrent/"*.hpp; do
        [ -f "$header" ] || continue
        root_headers=$((root_headers + 1))
    done
    [ "$root_headers" = "86" ] || return 1
    [ "$(find "$package_dir/Sources/LibTorrent/libtorrent/src" -type f -name '*.cpp' | wc -l | tr -d ' ')" = "177" ] || return 1
}

if verify_package "$TARGET_DIR"; then
    echo "LibTorrent уже распакован и проверен."
else
    TMP_DIR=$(mktemp -d "$VENDOR_DIR/LibTorrent.XXXXXX")
    trap 'rm -rf "$TMP_DIR"' EXIT HUP INT TERM
    tar -xzf "$ARCHIVE" -C "$TMP_DIR"
    if ! verify_package "$TMP_DIR"; then
        echo "Архив LibTorrent повреждён или неполон; старая зависимость не изменена." >&2
        exit 1
    fi
    rm -rf "$TARGET_DIR"
    mv "$TMP_DIR" "$TARGET_DIR"
    trap - EXIT HUP INT TERM
    echo "LibTorrent распакован: 526 файлов, 86 корневых заголовков, 177 исходников C++."
fi

# SwiftPM не может автоматически создать module map, когда LibTorrent.h
# находится рядом с каталогом libtorrent. Используем только ObjC umbrella header,
# сохраняя исходную структуру архива и не экспортируя весь C++-интерфейс.
cat > "$TARGET_DIR/Sources/LibTorrent/include/module.modulemap" <<'EOF'
module LibTorrent {
    umbrella header "LibTorrent.h"
    export *
}
EOF

# В Xcode framework-импорты <LibTorrent/...> разрешались через Headers.
# В SwiftPM заголовки лежат непосредственно в include, поэтому используем
# эквивалентные локальные импорты. Генерации LibTorrent-Swift.h в пакете нет;
# единственный используемый Swift-метод переносится ниже непосредственно на ObjC.
for header in "$TARGET_DIR/Sources/LibTorrent/include/"*.h; do
    if grep -q '^#import <LibTorrent/' "$header"; then
        HEADER_TMP=$(mktemp "${TMPDIR:-/tmp}/yamsync-libtorrent-header.XXXXXX")
        awk '{ if ($0 ~ /^#import <LibTorrent\/.*\.h>$/) { sub(/^#import <LibTorrent\//, "#import \""); sub(/>$/, "\"") } print }' \
            "$header" > "$HEADER_TMP"
        cat "$HEADER_TMP" > "$header"
        rm -f "$HEADER_TMP"
    fi
done
SESSION_SOURCE="$TARGET_DIR/Sources/LibTorrent/Core/Session.mm"
if grep -q '^#import "LibTorrent/LibTorrent-Swift.h"$' "$SESSION_SOURCE"; then
    SESSION_TMP=$(mktemp "${TMPDIR:-/tmp}/yamsync-libtorrent-session.XXXXXX")
    awk '$0 != "#import \"LibTorrent/LibTorrent-Swift.h\""' "$SESSION_SOURCE" > "$SESSION_TMP"
    cat "$SESSION_TMP" > "$SESSION_SOURCE"
    rm -f "$SESSION_TMP"
fi
if ! grep -q '^#import "MagnetURI.h"$' "$SESSION_SOURCE"; then
    SESSION_TMP=$(mktemp "${TMPDIR:-/tmp}/yamsync-libtorrent-session.XXXXXX")
    awk '{ print; if ($0 == "#import \"NSData+Hex.h\"") print "#import \"MagnetURI.h\"" }' \
        "$SESSION_SOURCE" > "$SESSION_TMP"
    cat "$SESSION_TMP" > "$SESSION_SOURCE"
    rm -f "$SESSION_TMP"
fi

# Перенос upstream Session.swift: во встроенном архиве нет Swift-файлов,
# поэтому восстанавливаем тот же security-scope метод в StorageModel на ObjC.
if ! grep -qF -- '- (BOOL)resolveSequrityScopes {' "$SESSION_SOURCE"; then
    SESSION_TMP=$(mktemp "${TMPDIR:-/tmp}/yamsync-libtorrent-session.XXXXXX")
    awk '
        $0 == "@implementation StorageModel : NSObject" && !added {
            print
            print "- (BOOL)resolveSequrityScopes {"
            print "    if (self.pathBookmark == nil) { self.allowed = NO; self.resolved = NO; return NO; }"
            print "    BOOL isStale = NO;"
            print "    NSError *error = nil;"
            print "    NSURL *resolvedURL = [NSURL URLByResolvingBookmarkData:self.pathBookmark options:0 relativeToURL:nil bookmarkDataIsStale:&isStale error:&error];"
            print "    if (resolvedURL == nil) {"
            print "        self.allowed = NO;"
            print "        self.resolved = NO;"
            print "        NSLog(@\"Storage bookmark resolution failed: %@\", error.localizedDescription);"
            print "        return NO;"
            print "    }"
            print "    self.URL = resolvedURL;"
            print "    self.resolved = YES;"
            print "    self.allowed = [resolvedURL startAccessingSecurityScopedResource];"
            print "    if (self.allowed) { [resolvedURL stopAccessingSecurityScopedResource]; }"
            print "    NSLog(@\"Path - %@ | write permissions - %@\", resolvedURL, self.allowed ? @\"YES\" : @\"NO\");"
            print "    if (isStale) {"
            print "        NSData *newBookmark = [resolvedURL bookmarkDataWithOptions:NSURLBookmarkCreationMinimalBookmark includingResourceValuesForKeys:nil relativeToURL:nil error:&error];"
            print "        if (newBookmark != nil) { self.pathBookmark = newBookmark; }"
            print "        else { NSLog(@\"Storage bookmark update failed: %@\", error.localizedDescription); }"
            print "    }"
            print "    return self.allowed;"
            print "}"
            added = 1
            next
        }
        { print }
    ' "$SESSION_SOURCE" > "$SESSION_TMP"
    cat "$SESSION_TMP" > "$SESSION_SOURCE"
    rm -f "$SESSION_TMP"
fi
if ! grep -qF -- '- (BOOL)resolveSequrityScopes {' "$SESSION_SOURCE"; then
    echo "Не удалось перенести реализацию StorageModel.resolveSequrityScopes." >&2
    exit 1
fi
if grep -q '^#import <LibTorrent/' "$TARGET_DIR/Sources/LibTorrent/include/"*.h; then
    echo "Не удалось адаптировать framework-импорты LibTorrent для SwiftPM." >&2
    exit 1
fi

# В этой конфигурации шифрование отключено, а WebRTC в libtorrent включён
# по умолчанию и требует OpenSSL/GnuTLS. Отключаем только WebRTC, сохраняя
# обычные BitTorrent-подключения, DHT и выбранный режим encryptionPolicy=disabled.
PACKAGE_MANIFEST="$TARGET_DIR/Package.swift"
if ! grep -q 'TORRENT_USE_RTC=0' "$PACKAGE_MANIFEST"; then
    PACKAGE_MANIFEST_TMP=$(mktemp "${TMPDIR:-/tmp}/yamsync-libtorrent-package.XXXXXX")
    awk '{ print; if ($0 ~ /\.define\("TORRENT_DISABLE_ENCRYPTION"\),/) print "                .define(\"TORRENT_USE_RTC=0\")," }' \
        "$PACKAGE_MANIFEST" > "$PACKAGE_MANIFEST_TMP"
    cat "$PACKAGE_MANIFEST_TMP" > "$PACKAGE_MANIFEST"
    rm -f "$PACKAGE_MANIFEST_TMP"
fi
if [ "$(grep -c 'TORRENT_USE_RTC=0' "$PACKAGE_MANIFEST")" != "2" ]; then
    echo "Не удалось согласовать флаги C и C++ для LibTorrent." >&2
    exit 1
fi

# try_signal отсутствует во встроенном архиве. mmap_storage.cpp включает его
# до проверки TORRENT_HAVE_MMAP, поэтому при отключённом mmap файл не компилируем.
if ! grep -q 'exclude: \["libtorrent/src/mmap_storage.cpp"\]' "$PACKAGE_MANIFEST"; then
    PACKAGE_MANIFEST_TMP=$(mktemp "${TMPDIR:-/tmp}/yamsync-libtorrent-package.XXXXXX")
    awk '{ if ($0 ~ /sources: \[/) print "            exclude: [\"libtorrent/src/mmap_storage.cpp\"],"; print }' \
        "$PACKAGE_MANIFEST" > "$PACKAGE_MANIFEST_TMP"
    cat "$PACKAGE_MANIFEST_TMP" > "$PACKAGE_MANIFEST"
    rm -f "$PACKAGE_MANIFEST_TMP"
fi
if [ "$(grep -c 'exclude: \["libtorrent/src/mmap_storage.cpp"\]' "$PACKAGE_MANIFEST")" != "1" ]; then
    echo "Не удалось исключить неиспользуемый mmap_storage.cpp из iOS target." >&2
    exit 1
fi

BOOST_FOUND=0
if [ -n "${BOOST_ROOT:-}" ]; then
    for include_dir in "$BOOST_ROOT/include" "$BOOST_ROOT"; do
        if [ -f "$include_dir/boost/asio.hpp" ]; then
            BOOST_FOUND=1
            break
        fi
    done
fi
if [ "$BOOST_FOUND" = "0" ]; then
    for include_dir in /opt/homebrew/include /usr/local/include; do
        if [ -f "$include_dir/boost/asio.hpp" ]; then
            BOOST_FOUND=1
            break
        fi
    done
fi
if [ "$BOOST_FOUND" = "0" ]; then
    echo "Не найдены заголовки Boost. Установите их командой: brew install boost" >&2
    exit 1
fi

echo "Заголовки Boost найдены. Теперь можно открыть iosApp.xcodeproj в Xcode."
