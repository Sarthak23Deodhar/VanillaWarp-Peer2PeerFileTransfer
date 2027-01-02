package com.transfer.gui;

import javax.swing.*;
import java.awt.*;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

/** Desktop launcher for the same WebRTC client used by browser peers. */
public class P2PApplicationGUI extends JFrame {
    private static final long serialVersionUID = 1L;
    private static final HttpClient HTTP = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(3))
        .followRedirects(HttpClient.Redirect.NEVER)
        .build();

    private final JTextField url = new JTextField("http://localhost:8080/", 32);
    private final JLabel statusLabel = new JLabel("Status: checking…");

    public P2PApplicationGUI() {
        super("VanillaWarp Launcher");
        setDefaultCloseOperation(JFrame.EXIT_ON_CLOSE);

        JPanel root = new JPanel(new BorderLayout(10, 12));
        root.setBorder(BorderFactory.createEmptyBorder(18, 20, 18, 20));

        JLabel heading = new JLabel("Server URL (start WebRelayServer first):");
        root.add(heading, BorderLayout.NORTH);

        JPanel center = new JPanel(new BorderLayout(6, 6));
        center.add(url, BorderLayout.CENTER);
        center.add(statusLabel, BorderLayout.SOUTH);
        root.add(center, BorderLayout.CENTER);

        JPanel actions = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 0));
        JButton refresh = new JButton("Check status");
        refresh.addActionListener(e -> checkStatus());
        JButton open = new JButton("Open VanillaWarp");
        open.addActionListener(e -> openBrowser());
        actions.add(refresh);
        actions.add(open);
        root.add(actions, BorderLayout.SOUTH);

        add(root);
        pack();
        setMinimumSize(new Dimension(420, 160));
        setLocationRelativeTo(null);
        checkStatus();
    }

    private URI validatedUri() {
        URI uri = URI.create(url.getText().trim());
        String scheme = uri.getScheme();
        if (!("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme)) || uri.getHost() == null || uri.getUserInfo() != null) {
            throw new IllegalArgumentException("Enter a valid HTTP or HTTPS server URL without credentials.");
        }
        return uri;
    }

    private void checkStatus() {
        statusLabel.setText("Status: checking…");
        new SwingWorker<String, Void>() {
            @Override
            protected String doInBackground() {
                try {
                    URI base = validatedUri();
                    String baseStr = base.toString().replaceAll("/+$", "");
                    URI statusUri = URI.create(baseStr + "/api/status");
                    HttpRequest req = HttpRequest.newBuilder(statusUri).timeout(Duration.ofSeconds(3)).GET().build();
                    HttpResponse<String> res = HTTP.send(req, HttpResponse.BodyHandlers.ofString());
                    if (res.statusCode() == 200 && res.body().contains("\"online\":true")) {
                        boolean relay = res.body().contains("\"relayConfigured\":true");
                        return relay ? "Status: online · relay configured" : "Status: online · direct first";
                    }
                    return "Status: unreachable (HTTP " + res.statusCode() + ")";
                } catch (Exception ex) {
                    return "Status: offline";
                }
            }

            @Override
            protected void done() {
                try {
                    statusLabel.setText(get());
                } catch (Exception ignored) {
                    statusLabel.setText("Status: offline");
                }
            }
        }.execute();
    }

    private void openBrowser() {
        try {
            URI uri = validatedUri();
            if (!Desktop.isDesktopSupported() || !Desktop.getDesktop().isSupported(Desktop.Action.BROWSE)) {
                throw new IllegalStateException("Cannot open a browser automatically. Open the URL manually.");
            }
            Desktop.getDesktop().browse(uri);
        } catch (Exception e) {
            JOptionPane.showMessageDialog(this, e.getMessage(), "Unable to open browser", JOptionPane.ERROR_MESSAGE);
        }
    }

    public static void main(String[] args) {
        SwingUtilities.invokeLater(() -> new P2PApplicationGUI().setVisible(true));
    }
}
