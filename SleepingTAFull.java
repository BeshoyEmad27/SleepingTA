

import java.awt.*;
import java.util.*;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.concurrent.locks.*;
import javax.swing.*;

public class SleepingTAFull extends JFrame {

    // UI controls
    private final JTextField taField = new JTextField("2", 4);
    private final JTextField chairsField = new JTextField("3", 4);
    private final JTextField studentsField = new JTextField("20", 5);
    private final JButton startBtn = new JButton("Start");
    private final JButton stopBtn = new JButton("Stop");
    private final JButton resetLogBtn = new JButton("Clear Log");

    // Stats labels
    private final JLabel taWorkingLabel = new JLabel("0");
    private final JLabel taSleepingLabel = new JLabel("0");
    private final JLabel studentsWaitingLabel = new JLabel("0");
    private final JLabel studentsHelpedLabel = new JLabel("0");
    private final JLabel studentsLaterLabel = new JLabel("0");

    // Log area
    private final JTextArea logArea = new JTextArea(10, 50);

    // Visual panel
    private final DrawPanel drawPanel = new DrawPanel();

    // Concurrency primitives (low-level)
    private ReentrantLock accessChairs;          // mutex protecting chairs & queue
    private Semaphore studentsSemaphore;         // counts waiting students (TA waits on it)
    // Queue of waiting students (for GUI and TA to consume)
    private final LinkedList<WaitingStudent> waitingQueue = new LinkedList<>();

    // State variables
    private volatile boolean running = false;
    private int totalChairs = 0;

    // Executors
    private ExecutorService taExecutor;
    private ScheduledExecutorService studentSpawner; // spawns/handles retry tasks

    // TA worker threads
    private final List<TAWorker> taWorkers = new ArrayList<>();

    // Counters
    private final AtomicInteger taWorking = new AtomicInteger(0);
    private final AtomicInteger taSleeping = new AtomicInteger(0);
    private final AtomicInteger studentsWaiting = new AtomicInteger(0);
    private final AtomicInteger studentsHelped = new AtomicInteger(0);
    private final AtomicInteger studentsWillComeLater = new AtomicInteger(0);
    private final AtomicInteger studentsSpawned = new AtomicInteger(0);

    // Random
    private final Random rng = new Random();

    // For mapping waiting chairs visually (index 0..chairs-1)
    // waitingQueue holds WaitingStudent objects that include desiredChairIndex
    // We'll let them occupy chairs in queue order and the DrawPanel will visualize using a copy of the queue.
    private final Object guiLock = new Object(); // protects draw-related snapshot copies

    public SleepingTAFull() {
        super("Sleeping TA — Full Version (Semaphores + GUI + Retries)");
        setDefaultCloseOperation(JFrame.EXIT_ON_CLOSE);
        setupUI();
        pack();
        setLocationRelativeTo(null);
    }

    private void setupUI() {
        JPanel top = new JPanel(new FlowLayout(FlowLayout.LEFT, 10, 8));
        top.add(new JLabel("#TAs:"));
        top.add(taField);
        top.add(new JLabel("#Chairs:"));
        top.add(chairsField);
        top.add(new JLabel("#Students:"));
        top.add(studentsField);
        top.add(startBtn);
        top.add(stopBtn);
        top.add(resetLogBtn);

        stopBtn.setEnabled(false);

        JPanel stats = new JPanel(new GridLayout(5, 2, 6, 6));
        stats.setBorder(BorderFactory.createTitledBorder("Live Stats"));
        stats.add(new JLabel("TAs working:"));
        stats.add(taWorkingLabel);
        stats.add(new JLabel("TAs sleeping:"));
        stats.add(taSleepingLabel);
        stats.add(new JLabel("Students waiting:"));
        stats.add(studentsWaitingLabel);
        stats.add(new JLabel("Students helped:"));
        stats.add(studentsHelpedLabel);
        stats.add(new JLabel("Students will come later:"));
        stats.add(studentsLaterLabel);

        logArea.setEditable(false);
        JScrollPane logScroll = new JScrollPane(logArea, JScrollPane.VERTICAL_SCROLLBAR_AS_NEEDED,
                JScrollPane.HORIZONTAL_SCROLLBAR_AS_NEEDED);
        logScroll.setPreferredSize(new Dimension(600, 180));

        drawPanel.setPreferredSize(new Dimension(800, 280));
        drawPanel.setBorder(BorderFactory.createTitledBorder("Room Visualization"));

        getContentPane().setLayout(new BorderLayout(8, 8));
        getContentPane().add(top, BorderLayout.NORTH);
        getContentPane().add(drawPanel, BorderLayout.CENTER);

        JPanel right = new JPanel(new BorderLayout(6, 6));
        right.add(stats, BorderLayout.NORTH);
        right.add(logScroll, BorderLayout.CENTER);

        getContentPane().add(right, BorderLayout.EAST);

        startBtn.addActionListener(e -> startSimulation());
        stopBtn.addActionListener(e -> stopSimulation());
        resetLogBtn.addActionListener(e -> logArea.setText(""));

        // UI update timer
        new javax.swing.Timer(150, e -> refreshUI()).start();
    }

    private void startSimulation() {
        if (running) {
            return;
        }
        int numTAs, numChairs, numStudents;
        try {
            numTAs = Integer.parseInt(taField.getText().trim());
            numChairs = Integer.parseInt(chairsField.getText().trim());
            numStudents = Integer.parseInt(studentsField.getText().trim());
            if (numTAs < 1 || numChairs < 0 || numStudents < 0) {
                throw new NumberFormatException();
            }
        } catch (NumberFormatException ex) {
            JOptionPane.showMessageDialog(this, "Please enter valid non-negative integers (TAs>=1).",
                    "Invalid input", JOptionPane.ERROR_MESSAGE);
            return;
        }

        // initialize concurrency primitives
        accessChairs = new ReentrantLock(true);
        studentsSemaphore = new Semaphore(0, true);
        waitingQueue.clear();

        totalChairs = Math.max(0, numChairs);

        taWorkers.clear();
        taExecutor = Executors.newFixedThreadPool(numTAs);
        studentSpawner = Executors.newScheduledThreadPool(Math.min(8, Math.max(2, numStudents / 3)));

        // reset counters
        taWorking.set(0);
        taSleeping.set(0);
        studentsWaiting.set(0);
        studentsHelped.set(0);
        studentsWillComeLater.set(0);
        studentsSpawned.set(0);

        running = true;
        startBtn.setEnabled(false);
        stopBtn.setEnabled(true);
        logArea.setText("");

        appendLog("Simulation STARTED: " + numTAs + " TA(s), " + numChairs + " chair(s), " + numStudents + " student(s).");

        // Start TA workers
        for (int i = 1; i <= numTAs; i++) {
            TAWorker ta = new TAWorker("TA-" + i);
            taWorkers.add(ta);
            taExecutor.submit(ta);
        }

        // Spawn students with small arrival random delays
        for (int i = 1; i <= numStudents; i++) {
            final int id = i;
            long delay = rng.nextInt(400) + (i * 10); // spread arrivals slightly
            studentSpawner.schedule(() -> spawnStudent("Student-" + id), delay, TimeUnit.MILLISECONDS);
        }
    }

    private void stopSimulation() {
        if (!running) {
            return;
        }
        running = false;
        appendLog("Stopping simulation...");
        // Shutdown spawners & TA threads
        if (studentSpawner != null) {
            studentSpawner.shutdownNow();
        }
        if (taExecutor != null) {
            for (TAWorker ta : taWorkers) {
                ta.shutdown();
            }
            taExecutor.shutdownNow();
        }
        startBtn.setEnabled(true);
        stopBtn.setEnabled(false);
    }

    private void spawnStudent(String name) {
        if (!running) {
            return;
        }
        studentsSpawned.incrementAndGet();
        StudentProcess sp = new StudentProcess(name);
        // run immediate (non-blocking)
        studentSpawner.execute(sp);
    }

    // Student process (Runnable) - tries to sit; if fails, schedules reattempt
    private class StudentProcess implements Runnable {

        private final String name;

        StudentProcess(String name) {
            this.name = name;
        }

        @Override
        public void run() {
            tryAttempt();
            // The thread ends here; if succeed the TA will complete helpedFuture.
        }

        private void tryAttempt() {
            if (!running) {
                return;
            }
            appendLog(name + " arrives and tries to enter TA room.");

            // Low-level mutex to check chairs
            boolean sat = false;
            accessChairs.lock();
            try {
                if (waitingQueue.size() < totalChairs) {
                    // Sit in waiting area: add waiting student object
                    WaitingStudent ws = new WaitingStudent(name);
                    waitingQueue.add(ws);
                    studentsWaiting.incrementAndGet();
                    sat = true;
                    appendLog(name + " sits in waiting chair. (Waiting now = " + studentsWaiting.get() + ")");
                    // Release a permit to notify TA
                    studentsSemaphore.release();
                }
            } finally {
                accessChairs.unlock();
            }

            if (!sat) {
                // No chair => will come later, schedule a retry after random delay 1-4s
                int later = studentsWillComeLater.incrementAndGet();
                appendLog(name + " finds no chair and will come later. (WillComeLater = " + later + ")");
                int delay = 1000 + rng.nextInt(4000); // 1s - 5s
                // schedule retry
                if (running) {
                    studentSpawner.schedule(this::retryAfterDelay, delay, TimeUnit.MILLISECONDS);
                }
            } else {
                // If sat, nothing more to do here: TA will pick them from queue eventually.
                // Optionally we could wait for the helpedFuture to complete; but we don't block here.
            }
            synchronized (guiLock) {
                drawPanel.setSnapshot(new ArrayList<>(waitingQueue));
            }
        }

        private void retryAfterDelay() {
            if (!running) {
                return;
            }
            // Decrement willComeLater because the student re-attempts (we keep count as cumulative in spec, but show current)
            // We treat studentsWillComeLater as cumulative count. (If you want current only, you'd track differently.)
            tryAttempt();
            synchronized (guiLock) {
                drawPanel.setSnapshot(new ArrayList<>(waitingQueue));
            }
        }
    }

    // WaitingStudent represents a student sitting in a chair (for GUI and TA handoff)
    private static class WaitingStudent {

        final String name;
        final CompletableFuture<Void> helped = new CompletableFuture<>();

        WaitingStudent(String name) {
            this.name = name;
        }
    }

    // TA worker: waits on studentsSemaphore, grabs next waiting student under lock, helps
    private class TAWorker implements Runnable {

        private final String name;
        private volatile boolean active = true;

        TAWorker(String name) {
            this.name = name;
        }

        public void shutdown() {
            active = false;
        }

        @Override
        public void run() {
            appendLog(name + " started.");
            while (running && active && !Thread.currentThread().isInterrupted()) {
                try {
                    // TA will block here if no student
                    taSleeping.incrementAndGet();
                    // Update GUI snapshot
                    refreshUI();
                    studentsSemaphore.acquire(); // waits until a student releases a permit
                    // woke up to serve a student
                    taSleeping.decrementAndGet();
                    taWorking.incrementAndGet();
                    WaitingStudent ws = null;
                    accessChairs.lock();
                    try {
                        // Take the next waiting student (FIFO)
                        if (!waitingQueue.isEmpty()) {
                            ws = waitingQueue.removeFirst();
                            studentsWaiting.decrementAndGet();
                            appendLog(name + " picks " + ws.name + " from chairs. (Waiting now = " + studentsWaiting.get() + ")");
                            // Update GUI snapshot after removing student
                            synchronized (guiLock) {
                                drawPanel.setSnapshot(new ArrayList<>(waitingQueue));
                            }
                        } else {
                            // This is a rare case due to concurrency - continue
                            appendLog(name + " woke but found no student (race).");
                            taWorking.decrementAndGet();
                            continue;
                        }
                    } finally {
                        accessChairs.unlock();
                    }
                    // Check for null to avoid potential null pointer dereference
                    if (ws == null) {
                        taWorking.decrementAndGet();
                        continue;
                    }
                    // simulate helping time
                    int helpTime = 500 + rng.nextInt(1000); // 0.5s - 1.5s
                    appendLog(name + " is helping " + ws.name + " (will take " + helpTime + "ms).");
                    // update GUI snapshot
                    synchronized (guiLock) {
                        drawPanel.setCurrentHelping(name, ws.name);
                    }
                    Thread.sleep(helpTime);

                    // help finished: record
                    studentsHelped.incrementAndGet();
                    appendLog(name + " finished helping " + ws.name + ". (Helped = " + studentsHelped.get() + ")");
                    // signal student that they were helped (if student awaits)
                    ws.helped.complete(null);

                    // clear current helping in GUI
                    synchronized (guiLock) {
                        drawPanel.clearCurrentHelping(name);
                    }

                    taWorking.decrementAndGet();
                    refreshUI();
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    appendLog(name + " interrupted, exiting.");
                    break;
                } catch (Exception ex) {
                    appendLog(name + " error: " + ex.getMessage());
                }
            }
            appendLog(name + " terminated.");
        }
    }

    // Append to log thread-safely (on EDT)
    private void appendLog(String s) {
        SwingUtilities.invokeLater(() -> {
            logArea.append("[" + nowTime() + "] " + s + "\n");
            logArea.setCaretPosition(logArea.getDocument().getLength());
            drawPanel.repaint();
        });
    }

    private String nowTime() {
        return java.time.LocalTime.now().withNano(0).toString();
    }

    // Periodically refresh UI labels
    private void refreshUI() {
        taWorkingLabel.setText(String.valueOf(taWorking.get()));
        taSleepingLabel.setText(String.valueOf(taSleeping.get()));
        studentsWaitingLabel.setText(String.valueOf(studentsWaiting.get()));
        studentsHelpedLabel.setText(String.valueOf(studentsHelped.get()));
        studentsLaterLabel.setText(String.valueOf(studentsWillComeLater.get()));
        // Update snapshot to reflect current waiting queue state
        if (accessChairs != null) {
            accessChairs.lock();
            try {
                synchronized (guiLock) {
                    drawPanel.setSnapshot(new ArrayList<>(waitingQueue));
                }
            } finally {
                accessChairs.unlock();
            }
        }
        drawPanel.repaint();
    }

    // ---- DrawPanel: visualizes chairs and TAs ----
    private class DrawPanel extends JPanel {

        // Snapshot of waiting students for painting
        private java.util.List<WaitingStudent> snapshot = new ArrayList<>();
        // Map TAName -> currently helping student name (or null if sleeping)
        private final Map<String, String> taHelpingMap = new ConcurrentHashMap<>();

        void setSnapshot(java.util.List<WaitingStudent> s) {
            snapshot = s;
            repaint();
        }

        void setCurrentHelping(String taName, String studentName) {
            taHelpingMap.put(taName, studentName);
            repaint();
        }

        void clearCurrentHelping(String taName) {
            taHelpingMap.remove(taName);
            repaint();
        }

        @Override
        protected void paintComponent(Graphics g) {
            super.paintComponent(g);
            // background
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);

            // draw TA area at top
            int taAreaHeight = 90;
            g2.setFont(new Font("SansSerif", Font.BOLD, 12));
            // Move "TAs:" label down to avoid overlapping with "Room Visualization" border title
            int taLabelY = 32;
            g2.drawString("TAs:", 10, taLabelY);

            int x = 10;
            int taBoxW = 160, taBoxH = 60;
            int gap = 10;
            int idx = 0;
            for (TAWorker ta : taWorkers) {
                String taName = ta.name;
                String helping = taHelpingMap.get(taName);
                int boxX = x + idx * (taBoxW + gap);
                int boxY = taLabelY + 8; // Position text below the label
                // Draw text without boxes
                g2.drawString(taName, boxX + 8, boxY + 18);
                if (helping != null) {
                    g2.drawString("Helping: " + helping, boxX + 8, boxY + 36);
                    // small icon
                    g2.drawString("\u2692", boxX + taBoxW - 28, boxY + 36); // hammer
                } else {
                    g2.drawString("Sleeping \uD83D\uDE34", boxX + 8, boxY + 36);
                }
                idx++;
            }

            // draw chairs area below
            int chairsY = taAreaHeight + 20;
            g2.drawString("Waiting Chairs:", 10, chairsY - 6);

            int chairsToDraw = totalChairs;
            int chairW = 90, chairH = 70;
            int chairGap = 12;
            int startX = 10;
            // draw chairs as boxes and fill with student names based on snapshot order
            for (int i = 0; i < chairsToDraw; i++) {
                int cx = startX + i * (chairW + chairGap);
                int cy = chairsY;
                g2.setColor(new Color(220, 230, 241));
                g2.fillRoundRect(cx, cy, chairW, chairH, 8, 8);
                g2.setColor(Color.BLACK);
                g2.drawRoundRect(cx, cy, chairW, chairH, 8, 8);
                g2.drawString("Chair " + (i + 1), cx + 6, cy + 16);

                // draw student if present in snapshot
                if (i < snapshot.size()) {
                    WaitingStudent ws = snapshot.get(i);
                    g2.setColor(new Color(197, 255, 197));
                    int sx = cx + 8, sy = cy + 28;
                    int studentBoxW = chairW - 16, studentBoxH = 32;
                    g2.fillRoundRect(sx, sy, studentBoxW, studentBoxH, 6, 6);
                    g2.setColor(Color.BLACK);
                    g2.drawRoundRect(sx, sy, studentBoxW, studentBoxH, 6, 6);
                    String label = shorten(ws.name, 20);
                    // Center the text in the box
                    FontMetrics fm = g2.getFontMetrics();
                    int textWidth = fm.stringWidth(label);
                    int textX = sx + (studentBoxW - textWidth) / 2;
                    int textY = sy + (studentBoxH / 2) + 5;
                    g2.drawString(label, textX, textY);
                }
            }

            // bottom area: summary
            int bottomY = chairsY + chairH + 28;
            g2.drawString("Summary: Spawned=" + studentsSpawned.get() + "  Waiting=" + studentsWaiting.get()
                    + "  Helped=" + studentsHelped.get() + "  WillComeLater(cumulative)=" + studentsWillComeLater.get(), 10, bottomY);

            g2.dispose();
        }

        private String shorten(String s, int max) {
            if (s.length() <= max) {
                return s;
            }
            return s.substring(0, max - 3) + "...";
        }
    }

    // Main entry point
    public static void main(String[] args) {
        SwingUtilities.invokeLater(() -> {
            SleepingTAFull frame = new SleepingTAFull();
            frame.setVisible(true);
        });
    }
}
