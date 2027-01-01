package com.caxture.manhuntuniversal.agent;

import org.objectweb.asm.*;
import java.lang.instrument.*;
import java.security.ProtectionDomain;
import java.util.*;
import static org.objectweb.asm.Opcodes.*;

/** Separate from recovery validation. All hooks are inert until every call site matches. */
final class SpearTransformer implements ClassFileTransformer {
    private static final String WORLD = "net/minecraft/world/";
    private static final String ENTITY = WORLD+"entity/Entity", LIVING = WORLD+"entity/LivingEntity";
    private static final String PLAYER = WORLD+"entity/player/Player", UTIL = WORLD+"entity/projectile/ProjectileUtil";
    private static final String BOX = WORLD+"phys/AABB", HIT = WORLD+"phys/EntityHitResult";
    private static final String KINETIC = WORLD+"item/component/KineticWeapon";
    private static final String PIERCE = WORLD+"item/component/PiercingWeapon";
    static final String HOOK = "com/caxture/manhuntuniversal/agent/SpearHooks";
    private static final String OBJ = "Ljava/lang/Object;", PRED = "Ljava/util/function/Predicate;";
    private static final String COLL = "Ljava/util/Collection;", MH = "Ljava/lang/invoke/MethodHandle;";
    private static final String REMEMBER = "(L"+ENTITY+";)V";
    private final Map<Class<?>,String> targets = new IdentityHashMap<>();
    private final Set<String> verified = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final boolean modern;

    SpearTransformer(String version) { modern = version.equals("26.3"); }

    void install(Instrumentation instrumentation, ClassLoader server) throws Exception {
        for (String name : List.of(ENTITY, UTIL, PIERCE, KINETIC, PLAYER)) {
            if (!modern && name.equals(PLAYER)) continue; // 1.21.11 already combines knockback.
            targets.put(Class.forName(name.replace('/','.'),false,server),name);
        }
        instrumentation.addTransformer(this,true);
        try {
            instrumentation.retransformClasses(targets.keySet().toArray(Class<?>[]::new));
            if (!verified.containsAll(targets.values()))
                throw new IllegalStateException("Unexpected spear bytecode, verified only " + verified);
        } catch (Exception | LinkageError failure) {
            instrumentation.removeTransformer(this);
            throw failure;
        }
    }

    @Override public byte[] transform(ClassLoader loader, String name, Class<?> type, ProtectionDomain domain, byte[] bytes) {
        if (type == null || !targets.containsKey(type)) return null;
        var reader = new ClassReader(bytes);
        var writer = new ClassWriter(reader,ClassWriter.COMPUTE_MAXS);
        var sites = new ArrayList<String>();
        reader.accept(new ClassVisitor(ASM9,writer) {
            @Override public MethodVisitor visitMethod(int flags, String method, String desc, String sig, String[] ex) {
                MethodVisitor out = super.visitMethod(flags,method,desc,sig,ex);
                boolean charge = name.equals(KINETIC) && method.equals("damageEntities");
                boolean jab = name.equals(PIERCE) && method.equals("attack");
                boolean scan = name.equals(UTIL) && method.equals("getManyEntityHitResult")
                        && desc.endsWith("FL"+WORLD+"level/ClipContext$Block;"+(modern ? "ZZ" : "Z")+")"+COLL);
                boolean move = name.equals(ENTITY) && method.equals("setBoundingBox") && desc.equals("(L"+BOX+";)V");
                boolean knockback = name.equals(PLAYER) && method.equals("causeExtraKnockback") && desc.endsWith("FZ)V");
                if (!(charge || jab || scan || move || knockback || name.equals(PLAYER) && method.equals("stabAttack"))) return out;
                return new MethodVisitor(ASM9,out) {
                    void hook(String key, String signature) {
                        sites.add(key);
                        super.visitMethodInsn(INVOKESTATIC,HOOK,key,signature,false);
                    }

                    void spear() {
                        visitVarInsn(ALOAD,1);
                        if (jab) {
                            visitVarInsn(ALOAD,2);
                            super.visitMethodInsn(INVOKEVIRTUAL,LIVING,"getItemBySlot",
                                    "(L"+WORLD+"entity/EquipmentSlot;)L"+WORLD+"item/ItemStack;",false);
                        }
                        visitFieldInsn(GETSTATIC,"net/minecraft/tags/ItemTags","SPEARS","Lnet/minecraft/tags/TagKey;");
                        super.visitMethodInsn(INVOKEVIRTUAL,WORLD+"item/ItemStack","is","(Lnet/minecraft/tags/TagKey;)Z",false);
                    }

                    @Override public void visitCode() {
                        super.visitCode();
                        if (move) {
                            visitVarInsn(ALOAD,0);
                            visitInsn(DUP);
                            visitFieldInsn(GETFIELD,ENTITY,"bb","L"+BOX+";");
                            hook("moving","("+OBJ+OBJ+")V");
                        }
                    }

                    @Override public void visitFieldInsn(int op, String owner, String field, String d) {
                        super.visitFieldInsn(op,owner,field,d);
                        if (knockback && op == GETFIELD && owner.equals(ENTITY) && field.equals("syncVelocity")) {
                            visitVarInsn(ILOAD,6);
                            hook("sync","(ZZ)Z");
                        }
                    }

                    @Override public void visitMethodInsn(int op, String owner, String called, String d, boolean itf) {
                        if ((charge || jab) && owner.equals(UTIL) && called.equals("getHitEntitiesAlong")) {
                            visitInsn(SWAP); // predicate, clip mode
                            spear();
                            visitVarInsn(ALOAD,charge ? 3 : 1);
                            visitTypeInsn(INSTANCEOF,PLAYER);
                            hook("mark","("+PRED+"ZZ)"+PRED);
                            visitInsn(SWAP);
                        }
                        if (charge && owner.equals(LIVING) && called.equals("rememberStabbedEntity") && d.equals(REMEMBER)) {
                            spear();
                            visitLdcInsn(new Handle(H_INVOKEVIRTUAL,LIVING,called,d,false));
                            hook("before","("+OBJ+OBJ+"Z"+MH+")V");
                            return;
                        }
                        boolean box = scan && owner.equals(ENTITY) && called.equals("getBoundingBox");
                        if (box) visitInsn(DUP);
                        super.visitMethodInsn(op,owner,called,d,itf);
                        if (box) {
                            visitVarInsn(ALOAD,5);
                            hook("box","("+OBJ+OBJ+PRED+")"+OBJ);
                            visitTypeInsn(CHECKCAST,BOX);
                        }
                        if (charge && owner.equals(LIVING) && called.equals("stabAttack")) {
                            // In both supported layouts slot 16 is the resolved target (including dragon parent).
                            visitVarInsn(ALOAD,3);
                            visitVarInsn(ALOAD,16);
                            spear();
                            visitLdcInsn(new Handle(H_INVOKEVIRTUAL,LIVING,"rememberStabbedEntity",REMEMBER,false));
                            hook("after","(Z"+OBJ+OBJ+"Z"+MH+")Z");
                        }
                        if (name.equals(PLAYER) && method.equals("stabAttack") && called.equals("causeExtraKnockback"))
                            sites.add("impulse");
                    }

                    @Override public void visitInsn(int op) {
                        if (scan && op == ARETURN) {
                            for (int i = 0; i < 6; i++) visitVarInsn(ALOAD,i);
                            visitVarInsn(FLOAD,6);
                            visitVarInsn(ALOAD,7);
                            visitLdcInsn(new Handle(H_INVOKESTATIC,UTIL,method,desc,false));
                            visitLdcInsn(new Handle(H_INVOKEVIRTUAL,BOX,"inflate","(D)L"+BOX+";",false));
                            visitLdcInsn(new Handle(H_INVOKEVIRTUAL,HIT,"getEntity","()L"+ENTITY+";",false));
                            hook("supplement","("+COLL+OBJ.repeat(5)+PRED+"F"+OBJ+MH.repeat(3)+")"+COLL);
                        }
                        super.visitInsn(op);
                    }
                };
            }
        },0);
        var expected = switch (name) {
            case ENTITY -> List.of("moving");
            case UTIL -> List.of("box","box","supplement");
            case KINETIC -> List.of("mark","before","after");
            case PIERCE -> List.of("mark");
            case PLAYER -> List.of("impulse","impulse","sync");
            default -> List.<String>of();
        };
        if (!sites.stream().sorted().toList().equals(expected.stream().sorted().toList())) return null;
        verified.add(name);
        return writer.toByteArray();
    }
}
