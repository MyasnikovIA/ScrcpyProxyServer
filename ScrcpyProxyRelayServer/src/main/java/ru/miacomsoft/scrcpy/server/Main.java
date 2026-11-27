package ru.miacomsoft.scrcpy.server;

/**
 * Точка входа relay-сервера.
 * <p>
 * Использование:
 * <pre>
 *   java -jar ScrcpyProxyRelayServer.jar [--port 7000] [--bind 0.0.0.0]
 * </pre>
 * Порт по умолчанию — 7000. Один порт обслуживает и control-, и data-соединения.
 */
public class Main {

    public static void main(String[] args) throws Exception {
        ServerConfig config = new ServerConfig();

        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "-p", "--port" -> {
                    if (i + 1 < args.length) config.setPort(Integer.parseInt(args[++i]));
                }
                case "-b", "--bind" -> {
                    if (i + 1 < args.length) config.setBindAddress(args[++i]);
                }
                case "-h", "--help" -> {
                    printHelp();
                    return;
                }
                default -> {
                    System.err.println("Неизвестный аргумент: " + args[i]);
                    printHelp();
                    System.exit(1);
                }
            }
        }

        RelayServer server = new RelayServer(config);
        Runtime.getRuntime().addShutdownHook(new Thread(server::stop, "relay-shutdown"));

        server.start();
        System.out.println("[relay] Listening on " + config.getBindAddress()
                + ":" + config.getPort() + " (threads: main + accept + per-connection)");

        // Блокируемся навсегда — сервер работает до SIGTERM / Ctrl+C.
        Thread.currentThread().join();
    }

    private static void printHelp() {
        System.out.println("""
                ScrcpyProxy Relay Server
                Usage: java -jar ScrcpyProxyRelayServer.jar [options]
                  -p, --port <int>     Порт для приёма соединений (по умолчанию 7000)
                  -b, --bind <addr>    Адрес привязки (по умолчанию 0.0.0.0)
                  -h, --help           Эта справка
                """);
    }
}