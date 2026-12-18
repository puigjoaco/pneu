# Distribución de Pneu

- Consulta `docs/ci.md` para los controles y los efectos de etiquetas y ejecuciones manuales. Sus destinos de publicación describen el original. GitLab es solo un espejo de lectura, sin pushes ni solicitudes de integración.
- Compila el paquete de escritorio y el APK desde el mismo `main` de Pneu. Conserva la configuración privada de cada equipo y la activación voluntaria, incluidos `desktop-alerts.toml` y `project-emojis.json`.
- Para Android usa la firma propia conservada fuera del repositorio. Comprueba la compatibilidad antes de actualizar. La versión de Play tiene otra firma. Pasar desde ella exige desinstalar y volver a vincular. No des por autorizada la pérdida de datos.
- Tras actualizar el paquete de escritorio, ejecuta `systemctl --user daemon-reload` antes de reiniciar `pneud`. Por SSH, `pneud` necesita `XDG_RUNTIME_DIR=/run/user/$(id -u)`.
- Comprueba por equipo la versión instalada y que las funciones y ajustes se conserven.

## Teléfono por ADB inalámbrico

- Repite la detección mDNS durante unos veinte segundos antes de concluir que el teléfono no aparece. Si `adb mdns services` sigue sin él, consulta a Avahi por D-Bus (`ServiceBrowserNew` y `ResolveService` de `_adb-tls-connect._tcp`). Usa la conexión por nombre de servicio TLS; otra por IP duplica el teléfono.
- No toques su interfaz mientras él lo usa: revisa antes `topResumedActivity`. Si `settings put` no aplica un ajuste autorizado, hazlo por ADB desde la interfaz del teléfono.
