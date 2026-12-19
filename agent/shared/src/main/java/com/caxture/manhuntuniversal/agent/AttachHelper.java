package com.caxture.manhuntuniversal.agent;

import com.sun.tools.attach.VirtualMachine;
import java.nio.file.Path;

/** Short-lived child of the server. Only load our own agent into the requesting parent. */
public final class AttachHelper {
    private AttachHelper() {}

    public static void main(String[] args) throws Exception {
        var parent = ProcessHandle.current().parent().orElseThrow();
        if (args.length != 1 || !args[0].equals(Long.toString(parent.pid()))) {
            throw new IllegalArgumentException("Expected the requesting server as parent");
        }
        var jar = Path.of(AttachHelper.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        var vm = VirtualMachine.attach(args[0]);
        try {
            vm.loadAgent(jar.toString());
        } finally {
            vm.detach();
        }
    }
}
