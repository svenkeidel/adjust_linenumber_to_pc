package adjustlinenumberstopc;

import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.util.Printer;

public class DebugMethodVisitor extends MethodVisitor {
	private final String prefix;

	public DebugMethodVisitor(MethodVisitor methodVisitor, String className, String methodName, String debugName) {
		super(Opcodes.ASM9, methodVisitor);
		this.prefix = debugName + " - " + className + "." + methodName;
	}

	@Override
	public void visitLineNumber(int line, Label start) {
		System.out.printf("[%s] --- Line: %d ---\n", prefix, line);
		super.visitLineNumber(line, start);
	}

	@Override
	public void visitInsn(int opcode) {
		System.out.printf("[%s] Instruction: %s\n", prefix, Printer.OPCODES[opcode]);
		super.visitInsn(opcode);
	}

	@Override
	public void visitVarInsn(int opcode, int varIndex) {
		System.out.printf("[%s] Local Var: %s (Index: %d)\n", prefix, Printer.OPCODES[opcode], varIndex);
		super.visitVarInsn(opcode, varIndex);
	}

	@Override
	public void visitMethodInsn(int opcode, String owner, String name, String descriptor, boolean isInterface) {
		System.out.printf("[%s] Call: %s -> %s.%s%s\n", prefix, Printer.OPCODES[opcode], owner, name, descriptor);
		super.visitMethodInsn(opcode, owner, name, descriptor, isInterface);
	}

	@Override
	public void visitFieldInsn(int opcode, String owner, String name, String descriptor) {
		System.out.printf("[%s] Field: %s -> %s.%s (%s)\n", prefix, Printer.OPCODES[opcode], owner, name, descriptor);
		super.visitFieldInsn(opcode, owner, name, descriptor);
	}
}
