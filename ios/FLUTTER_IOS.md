# Integración de `flutter_ui` en iOS (Add-to-App)

El módulo [`flutter_ui/`](../flutter_ui) es **100% compartido entre Android e iOS** y usa el mismo `MethodChannel`:

- Canal: `org.obsandroid.port/studio`
- Métodos:
  - `getState` -> JSON de estado (`scenes`, `activeScene`, `sources`, `audio`, `streaming`, `recording`, `studioMode`, `fps`, `render_ms`, `cpu`, `health`)
  - `executeAction` (`{"json": "..."}`) -> `switch_scene`, `transition`, `toggle_studio`, `toggle_stream`, `toggle_record`, `set_source_visible`, `set_volume`, `set_mute`
  - `attachPreview` (`width`, `height`) -> retorna `textureId` (`FlutterTexture` / `CVPixelBuffer` desde Metal/libobs)
  - `detachPreview`
  - `triggerVtuberGesture` (`id`, `durationMs`)
  - `setVtuberExpression` (`key`, `active`)
  - `setVtuberFraming` (`framing`)
  - `hasQtFallback` -> `false` en iOS (oculta el botón de cambio a Qt automáticamente)
  - `getDefaultUiMode` / `setDefaultUiMode`

## Compilar los frameworks de Flutter para Xcode (macOS)

```sh
cd flutter_ui
flutter build ios-framework --output=../out/ios-flutter-frameworks
```

En tu target Xcode de iOS (`ios/`), enlaza `App.xcframework` y `Flutter.xcframework` desde `out/ios-flutter-frameworks/Debug` (o `Release`) y registra el `FlutterMethodChannel(name: "org.obsandroid.port/studio", ...)` + `FlutterTextureRegistry` conectado al buffer Metal de `libobs`.
