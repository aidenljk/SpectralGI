package dev.spectralgi.desk;

import java.nio.file.Path;
import java.util.concurrent.Callable;
import javax.swing.Timer;

/** UI thread state. Only successful requests replace the current proof.
 * Reject saves until the displayed pixels agree with all controls. */
final class DeskSession implements AutoCloseable {
    enum State { IDLE, LOADING, GRADING, SAVING }
    interface View {
        void pending(State state);
        void ready(FilmTake.Proof proof, boolean reset);
        void failure(Throwable error);
        void finished(Path file);
    }

    private final View view;
    private final DeskJobs jobs = new DeskJobs();
    private final Timer settle;
    private State state = State.IDLE;
    private FilmTake.Proof current;
    private FilmTake.Settings target;

    DeskSession(View view) {
        this.view = view;
        settle = new Timer(160, event -> grade(target,false));
        settle.setRepeats(false);
    }
    State state() { return state; }
    boolean idle() { return state == State.IDLE; }
    FilmTake.Proof current() { return current; }

    private void begin(State next) {
        settle.stop();
        jobs.invalidate();
        state = next;
        view.pending(state);
    }
    private void fail(Throwable error) {
        state = State.IDLE;
        view.failure(error);
    }
    private void submit(Callable<FilmTake.Proof> action, boolean reset) {
        jobs.submit(action, proof -> {
            current = proof;
            state = State.IDLE;
            view.ready(proof,reset);
        }, this::fail);
    }
    void open(Path file) {
        if (state == State.SAVING) return;
        begin(State.LOADING);
        submit(() -> {
            FilmTake take = FilmTake.open(file);
            return take.develop(null, take.original);
        },true);
    }

    void attach(Path file, boolean camera) {
        if (!idle() || current == null) return;
        var before = current;
        begin(State.LOADING);
        submit(() -> {
            FilmTake old = before.plane().take();
            FilmTake t = camera ? FilmTake.open(old.reopen(),file) : old;
            var s = before.settings();
            FilmTake.Post post;
            if (!camera) post = FilmTake.Post.read(file,t);
            else post = s.post() == null ? null : FilmTake.Post.read(s.post().path(),t);
            var next = new FilmTake.Settings(s.layer(),s.steps(),s.look(),s.perceptual(),s.useRecorded(),post);
            return t.develop(before.plane(),next);
        },false);
    }

    void reload() {
        if (!idle() || current == null) return;
        var before = current;
        begin(State.LOADING);
        submit(() -> {
            FilmTake old = before.plane().take();
            var s = before.settings();
            FilmTake t = FilmTake.open(old.reopen(),old.view);
            FilmTake.Post post = s.post() == null ? null : FilmTake.Post.read(s.post().path(),t);
            var next = new FilmTake.Settings(s.layer(),s.steps(),s.look(),s.perceptual(),s.useRecorded(),post);
            var proof = t.develop(null,next);
            if (proof.display().getWidth() != before.display().getWidth()
                    || proof.display().getHeight() != before.display().getHeight())
                throw new java.io.IOException("Film size changed. Reopen the new film.");
            return proof;
        },false);
    }

    void grade(FilmTake.Settings desired, boolean defer) {
        if (current == null || state == State.LOADING || state == State.SAVING) return;
        var plane = current.plane();
        target = desired;
        begin(plane.layer() == desired.layer() ? State.GRADING : State.LOADING);
        if (desired.equals(current.settings())) {
            state = State.IDLE;
            view.ready(current,false);
        } else if (defer && state == State.GRADING) settle.restart();
        else submit(() -> plane.take().develop(plane,desired),false);
    }

    boolean save(Path path) {
        if (!idle() || current == null) return false;
        var frozen = current;
        begin(State.SAVING);
        jobs.submit(() -> DeskExport.save(path,frozen),file -> {
            state = State.IDLE;
            view.finished(file);
        },this::fail);
        return true;
    }

    @Override public void close() { settle.stop(); jobs.close(); }
}
