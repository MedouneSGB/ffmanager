package com.eyone.ffmpegstudio.service;

import com.eyone.ffmpegstudio.model.Job;
import com.eyone.ffmpegstudio.model.YoutubeUrls;
import javafx.application.Platform;
import javafx.collections.FXCollections;
import javafx.collections.ObservableList;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ConcurrentHashMap;
import java.util.Map;

/**
 * Gere la file de jobs.
 *
 * v1 : un seul worker (pool de taille 1) -> les jobs s'executent l'un apres
 * l'autre. C'est le comportement le plus previsible, surtout pour de la
 * compression (CPU-bound) ou paralleliser ralentirait tout.
 * On rendra la taille configurable plus tard.
 *
 * IMPORTANT : la liste 'jobs' est observable et lue par l'UI. Toute modif
 * des Property d'un Job depuis un thread de fond DOIT passer par
 * Platform.runLater (fait ici via le callback).
 */
public class JobQueueService {

    private final ObservableList<Job> jobs = FXCollections.observableArrayList();
    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "ffmpeg-worker");
        t.setDaemon(true); // ne bloque pas la fermeture de l'app
        return t;
    });
    private final Map<Job, Future<?>> futures = new ConcurrentHashMap<>();
    private final FFmpegRunner runner;
    private final YtDlpRunner ytDlpRunner;

    public JobQueueService(FFmpegRunner runner) {
        this(runner, null);
    }

    public JobQueueService(FFmpegRunner runner, YtDlpRunner ytDlpRunner) {
        this.runner = runner;
        this.ytDlpRunner = ytDlpRunner;
    }

    public ObservableList<Job> getJobs() { return jobs; }

    /** Ajoute un job a la file et le programme pour execution. */
    public void submit(Job job) {
        jobs.add(job);
        Future<?> future = executor.submit(() -> process(job));
        futures.put(job, future);
    }

    private void process(Job job) {
        // Si annule alors qu'il etait encore en attente
        if (job.getStatus() == Job.Status.ANNULE) return;

        job.markStarted();
        Platform.runLater(() -> job.setStatus(Job.Status.EN_COURS));
        try {
            boolean youtube = YoutubeUrls.isYoutubeUrl(job.getSource());
            int code;
            if (youtube) {
                if (ytDlpRunner == null) {
                    throw new IllegalStateException("yt-dlp n'est pas initialisé.");
                }
                code = ytDlpRunner.run(job, (frac, msg) -> Platform.runLater(() -> {
                    job.progressProperty().set(frac);
                    job.messageProperty().set(msg);
                    job.updateElapsed();
                }));
            } else {
                code = runner.run(job, (frac, msg) -> Platform.runLater(() -> {
                    job.progressProperty().set(frac);
                    job.messageProperty().set(msg);
                    job.updateElapsed();
                }));
            }
            final int exitCode = code;
            final boolean usedYtDlp = youtube;
            Platform.runLater(() -> {
                if (job.getStatus() == Job.Status.ANNULE) {
                    cleanupOutputFile(job);
                    return;
                }
                job.markFinished();
                job.setStatus(exitCode == 0 ? Job.Status.TERMINE : Job.Status.ECHEC);
                if (exitCode != 0) {
                    String existing = job.messageProperty().get();
                    boolean hasDetail = existing != null && (existing.startsWith("ERROR") || existing.contains("yt-dlp"));
                    if (!hasDetail) {
                        String tool = usedYtDlp ? "yt-dlp" : "FFmpeg";
                        job.messageProperty().set(tool + " a échoué (code " + exitCode + ")");
                    }
                    cleanupOutputFile(job);
                }
            });
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            Platform.runLater(() -> { 
                job.markFinished(); 
                job.setStatus(Job.Status.ANNULE); 
                cleanupOutputFile(job);
            });
        } catch (Exception e) {
            Platform.runLater(() -> {
                job.markFinished();
                job.setStatus(Job.Status.ECHEC);
                job.messageProperty().set(e.getMessage());
                cleanupOutputFile(job);
            });
        } finally {
            futures.remove(job);
        }
    }

    private void cleanupOutputFile(Job job) {
        try {
            java.io.File out = job.getOutput();
            if (out == null) {
                return;
            }
            if (out.exists() && out.delete()) {
                System.out.println("Fichier de sortie partiel supprime : " + out.getAbsolutePath());
            }
            java.io.File parent = out.getParentFile();
            if (parent == null || !parent.isDirectory()) {
                return;
            }
            String prefix = out.getName();
            java.io.File[] leftovers = parent.listFiles((dir, name) ->
                    name.startsWith(prefix) && (name.endsWith(".part") || name.endsWith(".ytdl")));
            if (leftovers != null) {
                for (java.io.File leftover : leftovers) {
                    if (leftover.delete()) {
                        System.out.println("Fichier temporaire yt-dlp supprimé : " + leftover.getAbsolutePath());
                    }
                }
            }
        } catch (Exception e) {
            System.err.println("Erreur suppression fichier partiel : " + e.getMessage());
        }
    }

    /**
     * Annule un job. Si en cours, tue le process FFmpeg.
     * Si encore en attente, l'empeche de demarrer.
     */
    public void cancel(Job job) {
        job.setStatus(Job.Status.ANNULE);
        Process p = job.getProcess();
        if (p != null && p.isAlive()) {
            p.destroy(); // SIGTERM ; destroyForcibly() si recalcitrant
        }
        Future<?> f = futures.get(job);
        if (f != null) f.cancel(true);
    }

    public void shutdown() {
        executor.shutdownNow();
    }
}
