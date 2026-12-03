package com.pty4j;

import org.junit.Test;
import org.junit.BeforeClass;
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
  @Test public void closeReleasesAllBlockedWriters() throws Exception {
    // Each case owns a fresh terminal. Exercise both descriptor-preservation settings.
    for (boolean preserve : new boolean[]{true, false}) {
      Path dir=Files.createTempDirectory("pty-blocked-write-");
      String script="import array,fcntl,os,pathlib,termios,time,tty\n"+
        "tty.setraw(0)\npathlib.Path('child.tty').write_text(os.ttyname(0))\nos.write(1,b'ready')\n"+
        "end=time.monotonic()+15\nwhile time.monotonic()<end:\n"+
        " p=array.array('i',[0]);fcntl.ioctl(0,termios.FIONREAD,p,True)\n"+
        " if p[0]>0:pathlib.Path('queued').write_text(str(p[0]))\n"+
        " time.sleep(0.01)\n";
      PtyProcess process=start(dir,script,preserve);
      ExecutorService callers=Executors.newFixedThreadPool(4);
      AtomicBoolean stop=new AtomicBoolean();AtomicInteger count=new AtomicInteger();
      List<Future<?>> writers=new ArrayList<>();Throwable primary=null;
      try {
        InputStream input=process.getInputStream();OutputStream output=process.getOutputStream();
        assertArrayEquals("ready".getBytes(StandardCharsets.US_ASCII),callers.submit(()->input.readNBytes(5)).get(5,TimeUnit.SECONDS));
        for(int n=0;n<3;n++)writers.add(callers.submit(()->{try{while(!stop.get()&&count.get()<262144){output.write("12345678".getBytes(StandardCharsets.US_ASCII));count.incrementAndGet();}}catch(IOException expected){assertEquals("Cannot write to a closed PTY",expected.getMessage());}}));
        long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(5),changed=System.nanoTime();int previous=-1;boolean stalled=false;
        while(System.nanoTime()<end){int now=count.get();if(now!=previous){previous=now;changed=System.nanoTime();}if(Files.exists(dir.resolve("queued"))&&now>0&&System.nanoTime()-changed>=TimeUnit.MILLISECONDS.toNanos(200)){stalled=true;break;}Thread.sleep(10);}
        assertTrue("Real terminal input must fill before checking close",stalled);
        stop.set(true);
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
            Process drain=new ProcessBuilder("/usr/bin/python3","-I","-c","import os,select,sys,time;f=os.open(sys.argv[1],os.O_RDONLY|os.O_NONBLOCK|os.O_NOCTTY);end=time.monotonic()+5\nwhile time.monotonic()<end:\n if select.select([f],[],[],0.01)[0]:\n  try:os.read(f,65536)\n  except OSError:break\n",Files.readString(dir.resolve("child.tty"))).start();
            try{for(Future<?> writer:writers)writer.get(5,TimeUnit.SECONDS);}finally{drain.destroyForcibly();assertTrue(drain.waitFor(5,TimeUnit.SECONDS));}
          }
        }catch(Throwable failure){failures.add(failure);}
        try{process.destroyForcibly();process.getOutputStream().close();process.getInputStream().close();assertTrue(process.waitFor(5,TimeUnit.SECONDS));}catch(Throwable failure){failures.add(failure);}
        callers.shutdownNow();try{assertTrue(callers.awaitTermination(5,TimeUnit.SECONDS));}catch(Throwable failure){failures.add(failure);}
        try{remove(dir);}catch(Throwable failure){failures.add(failure);}
        for(Throwable failure:failures){if(primary!=null)primary.addSuppressed(failure);else throw new AssertionError("PTY test cleanup failed",failure);}
      }
    }
  }

  @Test public void writeDeliversTheEntireRequestedSlice() throws Exception {
    Path dir=Files.createTempDirectory("pty-write-slice-");
    int length=256*1024;byte[] bytes=new byte[length+16];
    for(int n=0;n<length;n++)bytes[n+7]=(byte)(n*31+7);
    byte[] expected=Arrays.copyOfRange(bytes,7,7+length);
    String script="import hashlib,os,tty\ntty.setraw(0)\nos.write(1,b'ready')\n"+
      "left="+length+";h=hashlib.sha256()\nwhile left:\n b=os.read(0,min(left,8192));h.update(b);left-=len(b)\n"+
      "os.write(1,h.hexdigest().encode()+b'\\n')\nos.read(0,1)\n";
    PtyProcess process=start(dir,script,true);ExecutorService caller=Executors.newSingleThreadExecutor();
    try {
      InputStream input=process.getInputStream();OutputStream output=process.getOutputStream();
      assertArrayEquals("ready".getBytes(StandardCharsets.US_ASCII),caller.submit(()->input.readNBytes(5)).get(5,TimeUnit.SECONDS));
      Throwable failure=null;
      try{caller.submit(()->{try{output.write(bytes,7,length);}catch(IOException e){throw new UncheckedIOException(e);}}).get(5,TimeUnit.SECONDS);}catch(ExecutionException e){failure=e.getCause();}
      assertNull("A valid byte-array slice must be written completely",failure);
      StringBuilder digest=new StringBuilder();for(byte b:MessageDigest.getInstance("SHA-256").digest(expected))digest.append(String.format("%02x",b&255));
      assertEquals(digest+"\n",new String(caller.submit(()->input.readNBytes(65)).get(5,TimeUnit.SECONDS),StandardCharsets.US_ASCII));
    } finally {process.destroyForcibly();process.getOutputStream().close();process.getInputStream().close();assertTrue(process.waitFor(5,TimeUnit.SECONDS));caller.shutdownNow();assertTrue(caller.awaitTermination(5,TimeUnit.SECONDS));remove(dir);}
  }

  @Test public void aClosedOutputReportsTheWholeError() throws Exception {
    Path dir=Files.createTempDirectory("pty-write-closed-");
    PtyProcess process=start(dir,"import os,time,tty\ntty.setraw(0)\nos.write(1,b'ready')\ntime.sleep(15)",true);
    ExecutorService caller=Executors.newSingleThreadExecutor();
    try {
      InputStream input=process.getInputStream();OutputStream output=process.getOutputStream();
      assertArrayEquals("ready".getBytes(StandardCharsets.US_ASCII),caller.submit(()->input.readNBytes(5)).get(5,TimeUnit.SECONDS));
      output.close();
      IOException failure=assertThrows(IOException.class,()->output.write(new byte[8]));
      assertEquals("Cannot write to a closed PTY",failure.getMessage());
    } finally {process.destroyForcibly();process.getOutputStream().close();process.getInputStream().close();assertTrue(process.waitFor(5,TimeUnit.SECONDS));caller.shutdownNow();assertTrue(caller.awaitTermination(5,TimeUnit.SECONDS));remove(dir);}
  }

  private static PtyProcess start(Path dir,String script,boolean preserve) throws IOException {
    Path helper=dir.resolve("child.py");Files.writeString(helper,script);
    return new PtyProcessBuilder(new String[]{"/usr/bin/python3","-I",helper.toString()})
      .setDirectory(dir.toString()).setEnvironment(Map.of("PATH","/usr/bin:/bin","LANG","C.UTF-8","TERM","vt100"))
      .setUnixOpenTtyToPreserveOutputAfterTermination(preserve).setRedirectErrorStream(true).start();
  }
  private static String stacks(){StringBuilder result=new StringBuilder();Thread.getAllStackTraces().forEach((thread,stack)->{result.append(thread.getName()).append('\n');for(StackTraceElement line:stack)result.append(line).append('\n');});return result.toString();}
  private static void remove(Path dir) throws IOException {try(var paths=Files.walk(dir)){for(Path path:paths.sorted(Comparator.reverseOrder()).toArray(Path[]::new))Files.delete(path);}}
}
