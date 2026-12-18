# Avisos en Plasma virtual

Para comprobar solo el título basta un receptor D-Bus simulado, sin servidor gráfico. Para la entrega usa KWin virtual en el entorno desechable de `kde.md` del general, sin el teléfono, el servicio de Pneu ni la sesión gráfica del usuario. Conserva AppArmor. Si el encargo exige bwrap y el control del bus falla, conserva el aislamiento e informa del bloqueo.

Comprueba el socket, el dueño de cada nombre del bus y que sigan vivos los procesos. Espera a KWin, al gestor de actividades y a `org.freedesktop.Notifications` en ese orden. Si falta `org.freedesktop.ScreenSaver`, simula `GetActive` con respuesta falsa en `/ScreenSaver`. Antes de iniciar Plasma, sustituye `xdg-open` y el manejador `x-scheme-handler/t3code` por un simulador que solo deje una marca. Verifica que `org.freedesktop.portal.Desktop` no tenga dueño. No pulses el botón del aviso.

1. Usa el binario de prueba de la compilación actual de `pneud` con `--ignored --nocapture --exact core::desktop_alerts::tests::private_plasma`. Exige salida cero, el nombre exacto y una única prueba iniciada y aprobada. `desktop-visible` por sí solo no demuestra entrega.
2. Para comprobar el aspecto, carga el complemento Qt temporal solo en el Plasma de prueba. Verifica bus, pantalla y directorio privados. Señal y PNG deben partir de rutas absolutas inexistentes. Tras `desktop-visible`, espera al dibujo y emite la señal. Captura solo la ventana de notificación visible y expuesta. Abre la imagen y verifica que se creó entre la señal y el cierre.
3. Comprueba salidas y cierre en orden inverso. Una caída o salida anticipada invalida la ejecución. Si falla solo la captura, distingue entrega comprobada de aspecto sin verificar.
