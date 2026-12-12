#!/bin/bash
# Повторяемая сборка Release archive и IPA на macOS/GitHub Actions.
# Секреты принимаются только через переменные окружения и не выводятся в журнал.
set -euo pipefail

if [ "$(uname -s)" != "Darwin" ]; then
    echo "Этот сценарий предназначен только для macOS с установленным Xcode." >&2
    exit 1
fi

IOS_DIR=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
ROOT_DIR=$(CDPATH= cd -- "$IOS_DIR/.." && pwd)
BUILD_DIR=${BUILD_DIR:-"$ROOT_DIR/build/ios-ci"}
ARTIFACT_DIR=${ARTIFACT_DIR:-"$ROOT_DIR/artifacts"}
SIGNING_MODE=${SIGNING_MODE:-unsigned}
BUNDLE_ID=${BUNDLE_ID:-io.github.audiz.yamusic}
EXPORT_METHOD=${EXPORT_METHOD:-auto}

case "$SIGNING_MODE" in
    unsigned|signed) ;;
    *) echo "SIGNING_MODE должен быть unsigned или signed." >&2; exit 1 ;;
esac
case "$EXPORT_METHOD" in
    auto|development|ad-hoc|app-store-connect|enterprise) ;;
    *) echo "Недопустимый EXPORT_METHOD: $EXPORT_METHOD" >&2; exit 1 ;;
esac
if [[ ! "$BUNDLE_ID" =~ ^[A-Za-z0-9.-]+$ ]]; then
    echo "BUNDLE_ID содержит недопустимые символы." >&2
    exit 1
fi
for tool in xcodebuild security plutil zip unzip openssl; do
    command -v "$tool" >/dev/null 2>&1 || {
        echo "Не найдена необходимая утилита: $tool" >&2
        exit 1
    }
done

TEMP_DIR=$(mktemp -d "${TMPDIR:-/tmp}/yamsync-ios-ci.XXXXXX")
ARCHIVE_PATH="$BUILD_DIR/iosApp.xcarchive"
EXPORT_DIR="$BUILD_DIR/export"
PACKAGE_DIR="$BUILD_DIR/package"
KEYCHAIN_PATH="$TEMP_DIR/yamsync.keychain-db"
PROFILE_INSTALLED=""
KEYCHAIN_CREATED=0
ORIGINAL_KEYCHAINS=()

cleanup() {
    set +e
    if [ -n "$PROFILE_INSTALLED" ]; then
        rm -f "$PROFILE_INSTALLED"
    fi
    if [ "$KEYCHAIN_CREATED" = "1" ]; then
        if [ "${#ORIGINAL_KEYCHAINS[@]}" -gt 0 ]; then
            security list-keychains -d user -s "${ORIGINAL_KEYCHAINS[@]}" >/dev/null 2>&1
        fi
        security delete-keychain "$KEYCHAIN_PATH" >/dev/null 2>&1
    fi
    rm -rf "$TEMP_DIR" "$PACKAGE_DIR"
}
trap cleanup EXIT HUP INT TERM

xml_escape() {
    printf '%s' "$1" | sed \
        -e 's/&/\&amp;/g' \
        -e 's/</\&lt;/g' \
        -e 's/>/\&gt;/g' \
        -e 's/"/\&quot;/g' \
        -e "s/'/\&apos;/g"
}

plist_value() {
    /usr/libexec/PlistBuddy -c "Print :$1" "$2" 2>/dev/null || true
}

rm -rf "$BUILD_DIR"
mkdir -p "$BUILD_DIR" "$ARTIFACT_DIR"

echo "==> Xcode Release archive"
# Gradle вызывается штатным build phase проекта. Именно Xcode передаёт Compose
# PLATFORM_NAME, ARCHS и каталог готового приложения для синхронизации ресурсов.
# Archive всегда создаётся без подписи. В signed-режиме exportArchive подпишет его
# сертификатом и профилем, поэтому параметры подписи не смешиваются между этапами.
xcodebuild \
    -project "$IOS_DIR/iosApp.xcodeproj" \
    -scheme iosApp \
    -configuration Release \
    -destination 'generic/platform=iOS' \
    -archivePath "$ARCHIVE_PATH" \
    -derivedDataPath "$BUILD_DIR/DerivedData" \
    PRODUCT_BUNDLE_IDENTIFIER="$BUNDLE_ID" \
    CODE_SIGNING_ALLOWED=NO \
    CODE_SIGNING_REQUIRED=NO \
    CODE_SIGN_IDENTITY='' \
    archive

shopt -s nullglob
FRAMEWORK_CANDIDATES=("$ROOT_DIR"/shared/build/xcode-frameworks/Release/iphoneos*/ComposeApp.framework)
shopt -u nullglob
if [ "${#FRAMEWORK_CANDIDATES[@]}" -ne 1 ]; then
    echo "Ожидался один ComposeApp.framework для iphoneos, найдено: ${#FRAMEWORK_CANDIDATES[@]}" >&2
    exit 1
fi

shopt -s nullglob
ARCHIVED_APPS=("$ARCHIVE_PATH/Products/Applications/"*.app)
shopt -u nullglob
if [ "${#ARCHIVED_APPS[@]}" -ne 1 ]; then
    echo "В archive ожидалось ровно одно приложение, найдено: ${#ARCHIVED_APPS[@]}" >&2
    exit 1
fi
APP_PATH=${ARCHIVED_APPS[0]}
VERSION=$(plist_value CFBundleShortVersionString "$APP_PATH/Info.plist")
BUILD_NUMBER=$(plist_value CFBundleVersion "$APP_PATH/Info.plist")
[ -n "$VERSION" ] || VERSION=unknown
IPA_NAME="YamSync-FckCensor-ios-${VERSION}-${SIGNING_MODE}.ipa"
IPA_PATH="$ARTIFACT_DIR/$IPA_NAME"
rm -f "$IPA_PATH" "$IPA_PATH.sha256"

if [ "$SIGNING_MODE" = "unsigned" ]; then
    echo "==> Упаковка проверочного неподписанного IPA"
    mkdir -p "$PACKAGE_DIR/Payload"
    ditto "$APP_PATH" "$PACKAGE_DIR/Payload/$(basename "$APP_PATH")"
    (
        cd "$PACKAGE_DIR"
        zip -qry "$IPA_PATH" Payload
    )
else
    echo "==> Подготовка временного keychain и provisioning profile"
    for variable in IOS_CERTIFICATE_BASE64 IOS_CERTIFICATE_PASSWORD IOS_PROVISIONING_PROFILE_BASE64; do
        if [ -z "${!variable:-}" ]; then
            echo "Для подписанной сборки не задан секрет $variable." >&2
            exit 1
        fi
    done

    CERTIFICATE_PATH="$TEMP_DIR/certificate.p12"
    PROFILE_PATH="$TEMP_DIR/profile.mobileprovision"
    PROFILE_PLIST="$TEMP_DIR/profile.plist"
    printf '%s' "$IOS_CERTIFICATE_BASE64" | base64 -D > "$CERTIFICATE_PATH"
    printf '%s' "$IOS_PROVISIONING_PROFILE_BASE64" | base64 -D > "$PROFILE_PATH"
    chmod 600 "$CERTIFICATE_PATH" "$PROFILE_PATH"
    security cms -D -i "$PROFILE_PATH" -o "$PROFILE_PLIST"

    TEAM_ID=$(plist_value 'TeamIdentifier:0' "$PROFILE_PLIST")
    PROFILE_NAME=$(plist_value Name "$PROFILE_PLIST")
    PROFILE_UUID=$(plist_value UUID "$PROFILE_PLIST")
    APPLICATION_ID=$(plist_value 'Entitlements:application-identifier' "$PROFILE_PLIST")
    if [ -z "$TEAM_ID" ] || [ -z "$PROFILE_NAME" ] || [ -z "$PROFILE_UUID" ] || [ -z "$APPLICATION_ID" ]; then
        echo "Provisioning profile не содержит необходимых TeamIdentifier, Name, UUID или application-identifier." >&2
        exit 1
    fi

    PROFILE_BUNDLE_ID=${APPLICATION_ID#*.}
    if [[ "$PROFILE_BUNDLE_ID" == *"*"* ]]; then
        PROFILE_PREFIX=${PROFILE_BUNDLE_ID%\*}
        if [[ "$BUNDLE_ID" != "$PROFILE_PREFIX"* ]]; then
            echo "Bundle ID $BUNDLE_ID не соответствует wildcard-профилю $PROFILE_BUNDLE_ID." >&2
            exit 1
        fi
    elif [ "$BUNDLE_ID" != "$PROFILE_BUNDLE_ID" ]; then
        echo "Bundle ID $BUNDLE_ID не соответствует профилю $PROFILE_BUNDLE_ID." >&2
        exit 1
    fi

    if [ "$EXPORT_METHOD" = "auto" ]; then
        if [ "$(plist_value ProvisionsAllDevices "$PROFILE_PLIST")" = "true" ]; then
            EXPORT_METHOD=enterprise
        elif [ "$(plist_value 'Entitlements:get-task-allow' "$PROFILE_PLIST")" = "true" ]; then
            EXPORT_METHOD=development
        elif /usr/libexec/PlistBuddy -c 'Print :ProvisionedDevices' "$PROFILE_PLIST" >/dev/null 2>&1; then
            EXPORT_METHOD=ad-hoc
        else
            EXPORT_METHOD=app-store-connect
        fi
    fi
    echo "Профиль проверен. Метод export: $EXPORT_METHOD"

    while IFS= read -r keychain; do
        keychain=$(printf '%s\n' "$keychain" | sed 's/^[[:space:]]*"//; s/"[[:space:]]*$//')
        [ -n "$keychain" ] && ORIGINAL_KEYCHAINS+=("$keychain")
    done < <(security list-keychains -d user)

    KEYCHAIN_PASSWORD=$(openssl rand -hex 32)
    security create-keychain -p "$KEYCHAIN_PASSWORD" "$KEYCHAIN_PATH"
    KEYCHAIN_CREATED=1
    security set-keychain-settings -lut 21600 "$KEYCHAIN_PATH"
    security unlock-keychain -p "$KEYCHAIN_PASSWORD" "$KEYCHAIN_PATH"
    security import "$CERTIFICATE_PATH" -k "$KEYCHAIN_PATH" \
        -P "$IOS_CERTIFICATE_PASSWORD" -T /usr/bin/codesign -T /usr/bin/security
    security set-key-partition-list -S apple-tool:,apple: -s \
        -k "$KEYCHAIN_PASSWORD" "$KEYCHAIN_PATH" >/dev/null
    security list-keychains -d user -s "$KEYCHAIN_PATH" "${ORIGINAL_KEYCHAINS[@]}"
    if ! security find-identity -v -p codesigning "$KEYCHAIN_PATH" | grep -Eq '[1-9][0-9]* valid identities found'; then
        echo "В сертификате .p12 не найдена действующая codesigning identity." >&2
        exit 1
    fi

    PROFILE_DIR="$HOME/Library/MobileDevice/Provisioning Profiles"
    mkdir -p "$PROFILE_DIR"
    PROFILE_INSTALLED="$PROFILE_DIR/yamsync-ci-$$-$PROFILE_UUID.mobileprovision"
    cp "$PROFILE_PATH" "$PROFILE_INSTALLED"

    EXPORT_OPTIONS="$TEMP_DIR/ExportOptions.plist"
    ESCAPED_BUNDLE_ID=$(xml_escape "$BUNDLE_ID")
    ESCAPED_PROFILE_NAME=$(xml_escape "$PROFILE_NAME")
    ESCAPED_TEAM_ID=$(xml_escape "$TEAM_ID")
    cat > "$EXPORT_OPTIONS" <<EOF
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
    <key>method</key>
    <string>$EXPORT_METHOD</string>
    <key>destination</key>
    <string>export</string>
    <key>signingStyle</key>
    <string>manual</string>
    <key>teamID</key>
    <string>$ESCAPED_TEAM_ID</string>
    <key>provisioningProfiles</key>
    <dict>
        <key>$ESCAPED_BUNDLE_ID</key>
        <string>$ESCAPED_PROFILE_NAME</string>
    </dict>
    <key>compileBitcode</key>
    <false/>
    <key>stripSwiftSymbols</key>
    <true/>
</dict>
</plist>
EOF
    plutil -lint "$EXPORT_OPTIONS"

    echo "==> Подписанный exportArchive"
    mkdir -p "$EXPORT_DIR"
    xcodebuild -exportArchive \
        -archivePath "$ARCHIVE_PATH" \
        -exportPath "$EXPORT_DIR" \
        -exportOptionsPlist "$EXPORT_OPTIONS"

    shopt -s nullglob
    EXPORTED_IPAS=("$EXPORT_DIR/"*.ipa)
    shopt -u nullglob
    if [ "${#EXPORTED_IPAS[@]}" -ne 1 ]; then
        echo "Export должен был создать ровно один IPA, найдено: ${#EXPORTED_IPAS[@]}" >&2
        exit 1
    fi
    mv "${EXPORTED_IPAS[0]}" "$IPA_PATH"

    VERIFY_DIR="$BUILD_DIR/signature-check"
    mkdir -p "$VERIFY_DIR"
    ditto -x -k "$IPA_PATH" "$VERIFY_DIR"
    VERIFY_APPS=("$VERIFY_DIR/Payload/"*.app)
    if [ "${#VERIFY_APPS[@]}" -ne 1 ]; then
        echo "Не удалось найти приложение внутри подписанного IPA." >&2
        exit 1
    fi
    codesign --verify --deep --strict --verbose=2 "${VERIFY_APPS[0]}"
    if [ ! -f "${VERIFY_APPS[0]}/embedded.mobileprovision" ]; then
        echo "В подписанном приложении отсутствует embedded.mobileprovision." >&2
        exit 1
    fi
fi

unzip -t "$IPA_PATH" >/dev/null
IPA_SIZE=$(stat -f '%z' "$IPA_PATH")
IPA_SHA256=$(shasum -a 256 "$IPA_PATH" | awk '{print $1}')
printf '%s  %s\n' "$IPA_SHA256" "$IPA_NAME" > "$IPA_PATH.sha256"
cat > "$ARTIFACT_DIR/build-info.txt" <<EOF
Файл: $IPA_NAME
Режим: $SIGNING_MODE
Bundle ID: $BUNDLE_ID
Версия: $VERSION ($BUILD_NUMBER)
Размер: $IPA_SIZE байт
SHA-256: $IPA_SHA256
EOF

if [ -n "${GITHUB_STEP_SUMMARY:-}" ]; then
    {
        echo "### iOS IPA собран"
        echo
        echo "- Файл: \`$IPA_NAME\`"
        echo "- Режим: **$SIGNING_MODE**"
        echo "- Bundle ID: \`$BUNDLE_ID\`"
        echo "- Версия: **$VERSION ($BUILD_NUMBER)**"
        echo "- Размер: **$IPA_SIZE байт**"
        echo "- SHA-256: \`$IPA_SHA256\`"
        if [ "$SIGNING_MODE" = "unsigned" ]; then
            echo
            echo "Это проверочный неподписанный IPA. Непосредственно на обычный iPhone он не установится: сначала потребуется подпись."
        elif [ "$EXPORT_METHOD" = "app-store-connect" ]; then
            echo
            echo "Использован App Store профиль. Для прямой установки через sideloading обычно нужен Development или Ad Hoc профиль с UDID устройства."
        fi
    } >> "$GITHUB_STEP_SUMMARY"
fi

echo "==> Готово: $IPA_PATH"
echo "Размер: $IPA_SIZE байт"
echo "SHA-256: $IPA_SHA256"
