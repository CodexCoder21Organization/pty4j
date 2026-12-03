/*
 * Copyright (c) 2002, 2010 QNX Software Systems and others.
 * All rights reserved. This program and the accompanying materials
 * are made available under the terms of the Eclipse Public License v1.0
 * which accompanies this distribution, and is available at
 * http://www.eclipse.org/legal/epl-v10.html
 */
package com.pty4j.unix;

import com.pty4j.PtyProcess;
import com.pty4j.WinSize;
import kotlin.Pair;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;


/**
 * Pty - pseudo terminal support.
 */
public final class Pty {

  private final String mySlaveName;
  private final PTYInputStream myIn;
  private final PTYOutputStream myOut;
  private final Object myFDLock = new Object();
  private final Object myCloseLock = new Object();
  private final int[] myPipe = new int[]{-1, -1};
  private int myActiveIo;
  private CompletableFuture<Void> myIoFinished = CompletableFuture.completedFuture(null);

  private volatile int myMaster = -1;
  private volatile int mySlaveFD = -1;

  private static final boolean useSelect = isOSXLessThanOrEqualTo106();

  private static boolean isOSXLessThanOrEqualTo106() {
    if (System.getProperty("os.name").toLowerCase(Locale.US).startsWith("mac")) {
      String version = System.getProperty("os.version").toLowerCase(Locale.US);
      String[] strings = version.split("\\.");
      if (strings.length > 1 && strings[0].equals("10") && Integer.valueOf(strings[1]) <= 6) return true;
    }
    return false;
  }

  private static final Object PTSNAME_LOCK = new Object();

  public Pty() throws IOException {
    this(false, false);
  }

  /**
   * @deprecated use {@link #Pty()} instead
   */
  @Deprecated(forRemoval = true)
  public Pty(boolean console) throws IOException {
    this(console, false);
  }

  Pty(@SuppressWarnings("unused") boolean console,
      boolean openOpenTtyToPreserveOutputAfterTermination) throws IOException {
    Pair<Integer, String> masterSlave = openMaster();
    myMaster = masterSlave.getFirst();
    mySlaveName = masterSlave.getSecond();

    if (myMaster < 0 || mySlaveName == null) {
      throw new IOException("Util.exception.cannotCreatePty");
    }

    // Without this line, on macOS the slave side of the pty will be automatically closed on process termination, and it
    // will be impossible to read process output after exit. It has a side effect: the child process won't be terminated
    // until we've read all the output from it.
    //
    // See this report for details: https://developer.apple.com/forums/thread/663632
    mySlaveFD = openOpenTtyToPreserveOutputAfterTermination ? CLibrary.open(mySlaveName, CLibrary.O_WRONLY) : -1;

    myIn = new PTYInputStream(this);
    myOut = new PTYOutputStream(this);
    if (CLibrary.pipe(myPipe) < 0 || CLibrary.setNonBlocking(myMaster) < 0 ||
        CLibrary.setNonBlocking(myPipe[1]) < 0) {
      int error = CLibrary.errno();
      CLibrary.close(myMaster);
      if (mySlaveFD >= 0) CLibrary.close(mySlaveFD);
      for (int fd : myPipe) if (fd >= 0) CLibrary.close(fd);
      myMaster = mySlaveFD = myPipe[0] = myPipe[1] = -1;
      throw new IOException("Cannot configure PTY " + mySlaveName + " for cancellable IO: errno " + error);
    }
  }

  public String getSlaveName() {
    return mySlaveName;
  }

  public int getMasterFD() {
    return myMaster;
  }

  public @NotNull OutputStream getOutputStream() {
    return myOut;
  }

  public @NotNull InputStream getInputStream() {
    return myIn;
  }

  /**
   * Change terminal window size to given width and height.
   * <p>
   * This should only be used when the pseudo terminal is configured for use with a terminal emulation, i.e. when
   * {@link UnixPtyProcess#isConsoleMode()} returns {@code false}.
   *
   * @param winSize new window size
   */
  public void setWindowSize(@NotNull WinSize winSize, @Nullable PtyProcess process) throws UnixPtyException {
    PtyHelpers.getPtyExecutor().setWindowSize(myMaster, winSize, process);
  }


  /**
   * Returns the current window size of this Pty.
   *
   * @return a {@link com.pty4j.WinSize} instance with information about the master sid of the Pty.
   * @throws UnixPtyException in case obtaining the window size failed.
   */
  public @NotNull WinSize getWinSize(@Nullable PtyProcess process) throws UnixPtyException {
    return PtyHelpers.getPtyExecutor().getWindowSize(myMaster, process);
  }

  /**
   * Creates a pty pair (master file descriptor and slave path).
   * If creation fails, the master file descriptor is negative.
   *
   * @return the created pty pair
   */
  public static Pair<Integer, String> ptyMasterOpen() {

    PtyHelpers.OSFacade m_jpty = PtyHelpers.getInstance();

    String name = "/dev/ptmx";

    int fdm = m_jpty.getpt();

    if (fdm < 0) {
      return new Pair<>(-1, name);
    }
    if (m_jpty.grantpt(fdm) < 0) { /* grant access to slave */
      m_jpty.close(fdm);
      return new Pair<>(-2, name);
    }
    if (m_jpty.unlockpt(fdm) < 0) { /* clear slave's lock flag */
      m_jpty.close(fdm);
      return new Pair<>(-3, name);
    }

    String ptr = ptsname(m_jpty, fdm);

    if (ptr == null) { /* get slave's name */
      m_jpty.close(fdm);
      return new Pair<>(-4, name);
    }
    return new Pair<>(fdm, ptr);
  }

  private static String ptsname(PtyHelpers.OSFacade m_jpty, int fdm) {
    synchronized (PTSNAME_LOCK) {
      // ptsname() function is not thread-safe: http://man7.org/linux/man-pages/man3/ptsname.3.html
      return m_jpty.ptsname(fdm);
    }
  }


  private Pair<Integer, String> openMaster() {
    return ptyMasterOpen();
  }

  static int raise(long pid, int sig) {
    PtyHelpers.OSFacade m_jpty = PtyHelpers.getInstance();

    int status = m_jpty.killpg((int)pid, sig);

    if (status == -1) {
      status = m_jpty.kill((int)pid, sig);
    }

    return status;
  }

  public boolean isClosed() {
    return myMaster == -1;
  }

  public void close() throws IOException {
    synchronized (myCloseLock) {
      int master;
      CompletableFuture<Void> finished;
      synchronized (myFDLock) {
        master = myMaster;
        if (master == -1) return;
        myMaster = -1;
        finished = myIoFinished;
      }
      // Signal before waiting. IO claims keep descriptor numbers alive until each poll/syscall ends.
      breakRead();
      finished.join();
      IOException failure = null;
      int[] descriptors = new int[]{master, mySlaveFD, myPipe[0], myPipe[1]};
      mySlaveFD = myPipe[0] = myPipe[1] = -1;
      for (int fd : descriptors) {
        if (fd >= 0 && CLibrary.close(fd) < 0) {
          IOException error = new IOException("Cannot close PTY " + mySlaveName +
                                              " descriptor " + fd + ": errno " + CLibrary.errno());
          if (failure == null) failure = error;
          else failure.addSuppressed(error);
        }
      }
      if (failure != null) throw failure;
    }
  }

  @Override
  protected void finalize() throws Throwable {
    close();
    super.finalize();
  }

  void breakRead() {
    synchronized (myCloseLock) {
      if (myPipe[1] >= 0) CLibrary.write(myPipe[1], new byte[1], 1);
    }
  }

  private int beginIo() {
    synchronized (myFDLock) {
      if (myMaster == -1) return -1;
      if (myActiveIo++ == 0) myIoFinished = new CompletableFuture<>();
      return myMaster;
    }
  }

  private void endIo() {
    synchronized (myFDLock) {
      if (--myActiveIo == 0) myIoFinished.complete(null);
    }
  }

  int read(byte[] buf, int len) throws IOException {
    int fd = beginIo();
    if (fd == -1) return -1;
    try {
      while (!isClosed()) {
        boolean ready = useSelect ? select(myPipe[0], fd) : poll(myPipe[0], fd);
        if (!ready || isClosed()) return -1;
        int count = CLibrary.read(fd, buf, len);
        if (count >= 0) return count;
        int error = CLibrary.errno();
        if (error != CLibrary.EAGAIN && error != CLibrary.EINTR) return -1;
      }
      return -1;
    }
    finally {
      endIo();
    }
  }

  @SuppressWarnings("SpellCheckingInspection")
  private static boolean poll(int pipeFd, int fd) {
    Pollfd[] poll_fds = new Pollfd[]{
      new Pollfd(pipeFd, CLibrary.POLLIN),
      new Pollfd(fd, CLibrary.POLLIN)
    };
    while (CLibrary.poll(poll_fds, -1) <= 0) {
      int errno = CLibrary.errno();
      if (errno != CLibrary.EAGAIN && errno != CLibrary.EINTR) return false;
    }
    return (poll_fds[1].getRevents() & CLibrary.POLLIN) != 0;
  }

  private static boolean select(int pipeFd, int fd) {
    FDSet set = new fd_set();
    set.FD_SET(pipeFd);
    set.FD_SET(fd);
    CLibrary.select(Math.max(fd, pipeFd) + 1, set);
    return set.FD_ISSET(fd);
  }

  int write(byte[] buf, int offset, int len) throws IOException {
    int fd = beginIo();
    if (fd == -1) throw new IOException("Cannot write to a closed PTY");
    try {
      byte[] chunk = new byte[Math.min(len, 8192)];
      int total = 0;
      while (total < len) {
        int remaining = Math.min(chunk.length, len - total);
        System.arraycopy(buf, offset + total, chunk, 0, remaining);
        while (remaining > 0) {
          if (isClosed()) throw new IOException("Cannot write to a closed PTY");
          Pollfd[] descriptors = new Pollfd[]{
            new Pollfd(myPipe[0], CLibrary.POLLIN), new Pollfd(fd, CLibrary.POLLOUT)
          };
          int ready = CLibrary.poll(descriptors, -1);
          if (isClosed() || descriptors[0].getRevents() != 0) {
            throw new IOException("Cannot write to a closed PTY");
          }
          if (ready < 0) {
            int error = CLibrary.errno();
            if (error == CLibrary.EAGAIN || error == CLibrary.EINTR) continue;
            throw new IOException("Cannot wait to write to PTY " + mySlaveName + ": errno " + error);
          }
          int written = CLibrary.write(fd, chunk, remaining);
          if (written < 0) {
            int error = CLibrary.errno();
            if (error == CLibrary.EAGAIN || error == CLibrary.EINTR) continue;
            throw new IOException("Cannot write to PTY " + mySlaveName + ": errno " + error);
          }
          total += written;
          remaining -= written;
          if (remaining > 0 && written > 0) System.arraycopy(chunk, written, chunk, 0, remaining);
        }
      }
      return total;
    }
    finally {
      endIo();
    }
  }

}
