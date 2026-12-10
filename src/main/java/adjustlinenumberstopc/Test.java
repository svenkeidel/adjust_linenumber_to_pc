package adjustlinenumberstopc;

public class Test {
	public static void main(String[] args) {
		callee1();
		callee2();
	}

	private static void callee2() {
		new Exception().printStackTrace();
	}

	private static void callee1() {
		new Exception().printStackTrace();
	}
}
