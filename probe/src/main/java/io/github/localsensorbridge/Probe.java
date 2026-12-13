package io.github.localsensorbridge;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.os.Bundle;
import android.system.Os;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.UUID;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;

public final class Probe extends Instrumentation {
    private boolean emulator, plugins, page;
    private static native String media(String token);
    @Override public void onCreate(Bundle args) {
        super.onCreate(args);
        page = "page".equals(args.getString("mode"));
        plugins = "plugins".equals(args.getString("mode"));
        emulator = "emulator".equals(args.getString("media"));
        start();
    }

    private void testMedia() {
        Bundle report = new Bundle();
        String result;
        try {
            Context ctx = getTargetContext();
            startActivitySync(new android.content.Intent(ctx, MainActivity.class)
                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK));
            ctx.startForegroundService(new android.content.Intent(ctx, SensorService.class));
            for (int i=0; i<50 && SensorService.token==null; i++) Thread.sleep(100);
            if (SensorService.token == null) throw new IOException("No service");
            result = media(SensorService.token);
        } catch (Exception e) { result = e.toString(); }
        report.putString("stream", result);
        finish(result.startsWith("PASS") ? Activity.RESULT_OK : Activity.RESULT_CANCELED, report);
    }

    @Override public void onStart() {
        if (emulator) { testMedia(); return; }
        // Keep the whole test UID runnable during the deliberate timeout on Honor.
        if (plugins || page) startActivitySync(new android.content.Intent(getTargetContext(), MainActivity.class)
                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK));
        StringBuilder log = new StringBuilder();
        String token = UUID.randomUUID().toString().replace("-", "") + "testfixture";
        boolean ok = false;
        try (SensorServer real = new SensorServer(getTargetContext(), token, plugins);
             LocalServerSocket fixture = new LocalServerSocket("phonehw." + "x" + token.substring(1,16))) {
            FutureTask<Void> producer = new FutureTask<>(() -> {
                for (int trial=0; trial<3; ++trial) {
                    try (LocalSocket client = fixture.accept()) {
                        client.setSoTimeout(5000);
                        SensorServer.handle(client, token.substring(16).getBytes(StandardCharsets.US_ASCII),
                            Probe::synthetic);
                    }
                }
                return null;
            });
            Thread t = new Thread(producer);
            t.setDaemon(true);
            if (!plugins && !page) t.start();
            runGuest(log, token);
            if (!plugins && !page) producer.get(5,TimeUnit.SECONDS);
            if (page) {
                long limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(120);
                while (PluginPage.showing && System.nanoTime() < limit) Thread.sleep(100);
            }
            ok = true;
        } catch (Exception e) { log.append(e); }
        Bundle report = new Bundle();
        report.putString("stream", "\n" + log);
        finish(ok ? Activity.RESULT_OK : Activity.RESULT_CANCELED, report);
    }

    private static void synthetic(byte[] request, SensorServer.Response response) throws IOException {
        try {
            if (request.length < 1048576 || request[request.length-1] != 99) throw new IOException("body");
            boolean audio = request[3+4] == 'a';
            byte[] data = new byte[audio ? 640 : 1920*1080*3/2];
            response.packets("application/octet-stream", new JSONObject().put("size",data.length), sink -> {
                for (int i=0; i<24; ++i) {
                    Arrays.fill(data, (byte)i);
                    data[0]=0x51; data[1]=0x62; data[2]=0x73; data[3]=(byte)0x84;
                    sink.send(data, data.length, i*20000000L);
                }
            });
            response.finish();
        } catch (Exception e) { throw new IOException(e); }
    }

    private void runGuest(StringBuilder log,String name) throws Exception {
        Context ctx=getTargetContext();
        String lib=ctx.getApplicationInfo().nativeLibraryDir;
        File root=new File(ctx.getFilesDir(),"ubuntu");
        File out=new File(ctx.getFilesDir(),"result.txt");
        File view=new File(ctx.getFilesDir(),"dev-view");
        if (view.mkdir()) {
            for(String item:new String[]{"null","zero","urandom","kgsl-3d0"})
                Os.symlink("/dev/"+item,new File(view,item).getAbsolutePath());
        }
        ProcessBuilder pb=new ProcessBuilder(lib+"/libtawcroot.so","-s","-r",root.getAbsolutePath(),
            "-b",view.getAbsolutePath()+":/dev","-b","/proc:/proc","-b","/sys:/sys",
            "--","/usr/bin/env","-i","TU_DEBUG=startkgsl","VK_DRIVER_FILES=/opt/turnip/turnip.json",
            "XDG_RUNTIME_DIR=/tmp","LD_LIBRARY_PATH=/tmp","/tmp/guest",name);
        if (plugins || page) {
            pb.command(lib+"/libtawcroot.so","-s","-r",root.getAbsolutePath(),
                "-b",view.getAbsolutePath()+":/dev","-b","/proc:/proc","-b","/sys:/sys",
                "--","/usr/bin/env","-i","PATH=/usr/bin:/bin","HOME=/root",
                "LD_LIBRARY_PATH=/tmp","PHONEHW_TOKEN="+name,"/bin/sh",page ? "/tmp/page.sh" : "/tmp/plugins/test.sh");
            log.append("host pid=").append(android.os.Process.myPid()).append("\n");
        }
        java.lang.Process p=pb.directory(new File(root,"root")).redirectErrorStream(true).redirectOutput(out).start();
        if(!p.waitFor(plugins ? 180 : 35,TimeUnit.SECONDS)) { p.destroyForcibly(); throw new IOException("guest timeout"); }
        log.append(new String(Files.readAllBytes(out.toPath())));
        if(p.exitValue()!=0) throw new IOException("guest exit "+p.exitValue());
    }
}


