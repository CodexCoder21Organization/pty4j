package com.pty4j;

import org.junit.Test;
import org.junit.BeforeClass;
import com.sun.jna.Platform;
import com.sun.jna.platform.win32.Kernel32;
import com.sun.jna.platform.win32.Wincon;
import com.sun.jna.platform.win32.WinNT;
import com.sun.jna.ptr.IntByReference;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import static org.junit.Assert.*;

public class BlockingPtyWriteTest {
  @BeforeClass public static void configureNativeLibrary() {
    TestUtil.setLocalPtyLib();
  }
  @Test public void closeReleasesAllWriters() throws Exception {
    // Each case owns a fresh terminal. Exercise both descriptor-preservation settings.
    for (boolean preserve : new boolean[]{true, false}) {
      Path dir=Files.createTempDirectory("pty-blocked-write-");
      String script="import array,fcntl,os,pathlib,termios,time,tty\n"+
        "tty.setraw(0)\npathlib.Path('child.tty').write_text(os.ttyname(0))\nos.write(1,b'ready')\n"+
        "end=time.monotonic()+15\nwhile time.monotonic()<end:\n"+
        " p=array.array('i',[0]);fcntl.ioctl(0,termios.FIONREAD,p,True)\n"+
        " if p[0]>0:pathlib.Path('queued').write_text(str(p[0]))\n"+
        " time.sleep(0.01)\n";
      PtyProcess process=null;
      ExecutorService callers=Executors.newFixedThreadPool(4);
      AtomicBoolean stop=new AtomicBoolean();AtomicInteger count=new AtomicInteger();
      List<Future<?>> writers=new ArrayList<>();Throwable primary=null;
      try {
        process=Platform.isWindows() ? startWindows(dir,"hold") : start(dir,script,preserve);
        InputStream input=process.getInputStream();OutputStream output=process.getOutputStream();
        if (Platform.isWindows()) awaitFile(dir.resolve("ready"));
        else assertArrayEquals("ready".getBytes(StandardCharsets.US_ASCII),callers.submit(()->input.readNBytes(5)).get(5,TimeUnit.SECONDS));
        for(int n=0;n<3;n++)writers.add(callers.submit(()->{try{while(!stop.get()&&count.get()<262144){output.write("12345678".getBytes(StandardCharsets.US_ASCII));count.incrementAndGet();}}catch(IOException expected){if(Platform.isWindows())throw new UncheckedIOException(expected);assertEquals("Cannot write to a closed PTY",expected.getMessage());}}));
        long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(5),changed=System.nanoTime();int previous=-1;boolean stalled=false;
        while(System.nanoTime()<end){int now=count.get();if(now!=previous){previous=now;changed=System.nanoTime();}if(Files.exists(dir.resolve("queued"))&&now>0&&(Platform.isWindows()||System.nanoTime()-changed>=TimeUnit.MILLISECONDS.toNanos(200))){stalled=true;break;}Thread.sleep(10);}
        assertTrue(Platform.isWindows() ? "The real console must receive input before checking concurrent close" :
          "Real terminal input must fill before checking close",stalled);
        // Unix must release actual full-terminal writes. WinPTY accepts console events
        // without a fixed byte queue, so keep real writers running during its close.
        if (!Platform.isWindows()) stop.set(true);
        callers.submit(()->{
          Thread.currentThread().interrupt();
          try {
            output.close();
            assertTrue("Close must retain the caller interrupt flag", Thread.currentThread().isInterrupted());
          } catch(IOException e) {
            throw new UncheckedIOException(e);
          } finally {
            Thread.interrupted();
          }
        }).get(5,TimeUnit.SECONDS);
        stop.set(true);
        for(Future<?> writer:writers){
          try{writer.get(5,TimeUnit.SECONDS);}catch(TimeoutException e){throw new AssertionError("Closing a full PTY must release every writer\n"+stacks(),e);}
        }
        output.close();
      } catch(Throwable failure){primary=failure;throw failure;}
      finally {
        stop.set(true);
        List<Throwable> failures=new ArrayList<>();
        try {
          if(writers.stream().anyMatch(f->!f.isDone())&&Files.exists(dir.resolve("child.tty"))){
            Process drain=new ProcessBuilder(Platform.isFreeBSD() ? "/usr/local/bin/python3" : "/usr/bin/python3","-I","-c","import os,select,sys,time;f=os.open(sys.argv[1],os.O_RDONLY|os.O_NONBLOCK|os.O_NOCTTY);end=time.monotonic()+5\nwhile time.monotonic()<end:\n if select.select([f],[],[],0.01)[0]:\n  try:os.read(f,65536)\n  except OSError:break\n",Files.readString(dir.resolve("child.tty"))).start();
            try{for(Future<?> writer:writers)writer.get(5,TimeUnit.SECONDS);}finally{drain.destroyForcibly();assertTrue(drain.waitFor(5,TimeUnit.SECONDS));}
          }
        }catch(Throwable failure){failures.add(failure);}
        cleanup(process,callers,dir,primary,failures);
      }
    }
  }

  @Test public void writeDeliversTheEntireRequestedSlice() throws Exception {
    Path dir=Files.createTempDirectory("pty-write-slice-");
    int length=256*1024;byte[] bytes=new byte[length+16];
    for(int n=0;n<length;n++)bytes[n+7]=Platform.isWindows() ? (byte)('a'+n%26) : (byte)(n*31+7);
    byte[] expected=Arrays.copyOfRange(bytes,7,7+length);
    String script="import hashlib,os,tty\ntty.setraw(0)\nos.write(1,b'ready')\n"+
      "left="+length+";h=hashlib.sha256()\nwhile left:\n b=os.read(0,min(left,8192));h.update(b);left-=len(b)\n"+
      "marker=b''\nwhile len(marker)<3: marker+=os.read(0,3-len(marker))\n"+
      "assert marker==b'END',repr(marker)\nos.write(1,h.hexdigest().encode()+b'\\n')\nos.read(0,1)\n";
    PtyProcess process=null;ExecutorService caller=Executors.newSingleThreadExecutor();
    Throwable primary=null;
    try {
      process=Platform.isWindows() ? startWindows(dir,"slice",Integer.toString(length)) : start(dir,script,true);
      InputStream input=process.getInputStream();OutputStream output=process.getOutputStream();
      if (Platform.isWindows()) awaitFile(dir.resolve("ready"));
      else assertArrayEquals("ready".getBytes(StandardCharsets.US_ASCII),caller.submit(()->input.readNBytes(5)).get(5,TimeUnit.SECONDS));
      Throwable failure=null;
      try{caller.submit(()->{try{output.write(bytes,7,length);}catch(IOException e){throw new UncheckedIOException(e);}}).get(5,TimeUnit.SECONDS);}catch(ExecutionException e){failure=e.getCause();}
      assertNull("A valid byte-array slice must be written completely",failure);
      // The child must see this immediately after the slice: trailing bytes are an error too.
      output.write("END".getBytes(StandardCharsets.US_ASCII));
      StringBuilder digest=new StringBuilder();for(byte b:MessageDigest.getInstance("SHA-256").digest(expected))digest.append(String.format("%02x",b&255));
      if (Platform.isWindows()) {
        awaitFile(dir.resolve("digest"));
        assertEquals(digest.toString(), Files.readString(dir.resolve("digest")));
      } else assertEquals(digest+"\n",new String(caller.submit(()->input.readNBytes(65)).get(5,TimeUnit.SECONDS),StandardCharsets.US_ASCII));
    } catch(Throwable failure){primary=failure;throw failure;}
    finally {cleanup(process,caller,dir,primary,new ArrayList<>());}
  }

  @Test public void closedOutputUsesThePlatformContract() throws Exception {
    Path dir=Files.createTempDirectory("pty-write-closed-");
    PtyProcess process=null;
    ExecutorService caller=Executors.newSingleThreadExecutor();
    Throwable primary=null;
    try {
      process=Platform.isWindows() ? startWindows(dir,"closed") :
        start(dir,"import os,time,tty\ntty.setraw(0)\nos.write(1,b'ready')\ntime.sleep(15)",true);
      InputStream input=process.getInputStream();OutputStream output=process.getOutputStream();
      if (Platform.isWindows()) awaitFile(dir.resolve("ready"));
      else assertArrayEquals("ready".getBytes(StandardCharsets.US_ASCII),caller.submit(()->input.readNBytes(5)).get(5,TimeUnit.SECONDS));
      output.close();
      if (Platform.isWindows()) {
        // WinPTY reports no error for writes after close; Unix reports IOException.
        // Both valid writes and repeated close must return without error on WinPTY.
        output.write("after-close".getBytes(StandardCharsets.US_ASCII));
        output.close();
      } else {
        IOException failure=assertThrows(IOException.class,()->output.write(new byte[8]));
        assertEquals("Cannot write to a closed PTY",failure.getMessage());
      }
    } catch(Throwable failure){primary=failure;throw failure;}
    finally {cleanup(process,caller,dir,primary,new ArrayList<>());}
  }

  private static PtyProcess startWindows(Path dir, String... args) throws IOException {
    // Use the test JDK and its existing JNA dependency; no Windows Python installation is needed.
    List<String> command=new ArrayList<>(Arrays.asList(TestUtil.getJavaCommand(WindowsChild.class,args)));
    command.add(1,"-Xmx128m");
    return new PtyProcessBuilder(command.toArray(new String[0]))
      .setDirectory(dir.toString()).setRedirectErrorStream(true).start();
  }

  private static void awaitFile(Path file) throws Exception {
    long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);
    while (!Files.exists(file) && System.nanoTime()<deadline) Thread.sleep(10);
    assertTrue("The real child did not publish " + file, Files.exists(file));
  }

  /** Real Windows console peer. Files acknowledge readiness and receipt without VT formatting. */
  public static class WindowsChild {
    public static void main(String[] args) throws Exception {
      WinNT.HANDLE input=Kernel32.INSTANCE.GetStdHandle(Wincon.STD_INPUT_HANDLE);
      IntByReference mode=new IntByReference();
      if (!Kernel32.INSTANCE.GetConsoleMode(input,mode) ||
          !Kernel32.INSTANCE.SetConsoleMode(input,mode.getValue() &
            ~(Wincon.ENABLE_ECHO_INPUT | Wincon.ENABLE_LINE_INPUT | Wincon.ENABLE_PROCESSED_INPUT))) {
        throw new IOException("Cannot configure the test child's console input: " + Kernel32.INSTANCE.GetLastError());
      }
      Files.writeString(Path.of("ready"),"ready");
      if (args[0].equals("hold") || args[0].equals("closed")) {
        long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(15);
        while (System.nanoTime()<deadline) {
          IntByReference queued=new IntByReference();
          if (!Kernel32.INSTANCE.GetNumberOfConsoleInputEvents(input,queued)) {
            throw new IOException("Cannot inspect the test child's input queue: " + Kernel32.INSTANCE.GetLastError());
          }
          if (queued.getValue()>0) Files.writeString(Path.of("queued"),Integer.toString(queued.getValue()));
          Thread.sleep(10);
        }
      } else if (args[0].equals("slice")) {
        int left=Integer.parseInt(args[1]);
        MessageDigest digest=MessageDigest.getInstance("SHA-256");
        byte[] buffer=new byte[8192];
        while (left>0) {
          int count=System.in.read(buffer,0,Math.min(left,buffer.length));
          if (count<0) throw new EOFException("Input ended with " + left + " slice bytes missing");
          digest.update(buffer,0,count);
          left-=count;
        }
        byte[] marker=System.in.readNBytes(3);
        if (!Arrays.equals("END".getBytes(StandardCharsets.US_ASCII),marker)) {
          throw new IOException("Unexpected bytes after the requested slice: " + Arrays.toString(marker));
        }
        StringBuilder hex=new StringBuilder();
        for (byte value:digest.digest()) hex.append(String.format("%02x",value&255));
        Files.writeString(Path.of("digest.tmp"),hex.toString());
        Files.move(Path.of("digest.tmp"),Path.of("digest"),StandardCopyOption.ATOMIC_MOVE);
        System.in.read();
      } else throw new IllegalArgumentException("Unknown child scenario: " + args[0]);
    }
  }

  private static PtyProcess start(Path dir,String script,boolean preserve) throws IOException {
    Path helper=dir.resolve("child.py");Files.writeString(helper,script);
    return new PtyProcessBuilder(new String[]{Platform.isFreeBSD() ? "/usr/local/bin/python3" : "/usr/bin/python3","-I",helper.toString()})
      .setDirectory(dir.toString()).setEnvironment(Map.of("PATH","/usr/local/bin:/usr/bin:/bin","LANG","C.UTF-8","TERM","vt100"))
      .setUnixOpenTtyToPreserveOutputAfterTermination(preserve).setRedirectErrorStream(true).start();
  }
  private static void cleanup(PtyProcess process,ExecutorService callers,Path dir,
                              Throwable primary,List<Throwable> failures) throws Exception {
    // Attempt every cleanup action, including when child startup or an earlier close failed.
    if (process!=null) {
      try{process.destroyForcibly();}catch(Throwable failure){failures.add(failure);}
      try{process.getOutputStream().close();}catch(Throwable failure){failures.add(failure);}
      try{process.getInputStream().close();}catch(Throwable failure){failures.add(failure);}
      try{assertTrue("The child did not stop",process.waitFor(5,TimeUnit.SECONDS));}catch(Throwable failure){failures.add(failure);}
    }
    callers.shutdownNow();
    try{assertTrue("The callers did not stop",callers.awaitTermination(5,TimeUnit.SECONDS));}catch(Throwable failure){failures.add(failure);}
    try{remove(dir);}catch(Throwable failure){failures.add(failure);}
    if(primary!=null)for(Throwable failure:failures)primary.addSuppressed(failure);
    else if(!failures.isEmpty()) {
      AssertionError failure=new AssertionError("PTY test cleanup failed",failures.get(0));
      for(int i=1;i<failures.size();i++)failure.addSuppressed(failures.get(i));
      throw failure;
    }
  }
  private static String stacks(){StringBuilder result=new StringBuilder();Thread.getAllStackTraces().forEach((thread,stack)->{result.append(thread.getName()).append('\n');for(StackTraceElement line:stack)result.append(line).append('\n');});return result.toString();}
  private static void remove(Path dir) throws IOException {try(var paths=Files.walk(dir)){for(Path path:paths.sorted(Comparator.reverseOrder()).toArray(Path[]::new))Files.delete(path);}}
}
