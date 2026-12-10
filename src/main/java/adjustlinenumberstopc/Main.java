package adjustlinenumberstopc;

import java.io.*;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.URI;
import java.nio.ByteOrder;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.JarOutputStream;
import java.util.spi.ToolProvider;
import java.util.stream.Stream;

import org.apache.commons.io.FileUtils;
import org.apache.commons.io.IOUtils;
import org.objectweb.asm.*;
import org.objectweb.asm.tree.ClassNode;

public class Main {
	public static void main(String[] args) throws Exception {
		if (args.length < 1) {
			System.err.println("CLASS_OR_JAR_INPUT [CLASS_OR_JAR_OUTPUT]");
			System.err.println("e.g. a/b/c.class a/b/c-modified.class");
			System.err.println("or original.jar modified.jar");
			System.err.println();
			System.err.println(
					"Alternatively, you can only specify a single file, which is then used as input and output");
			System.err.println("(modified in-place) without backup!");
			System.err.println("Note that you cannot mix JARs and class files via input/output");
			System.exit(1);

		}

		Path input = Paths.get(args[0]);
		if (!Files.exists(input)) {
			System.err.println("File does not exist: " + input.toAbsolutePath());
			System.exit(2);
		}

		Path output = input;
		if (args.length > 1) {
			output = Paths.get(args[1]);
			if (output.toAbsolutePath().getParent() != null) {
				Files.createDirectories(output.toAbsolutePath().getParent());
			}
		}

		if (input.getFileName().toString().toLowerCase().endsWith(".class")) {
			try (InputStream in = new FileInputStream(new File(args[0]));) {
				ByteArrayOutputStream out = new ByteArrayOutputStream();
				instrument(in, out);
				try (FileOutputStream fos = new FileOutputStream(output.toFile())) {
					fos.write(out.toByteArray());
				}
			}
		} else if(input.getFileName().toString().toLowerCase().endsWith(".jar")) {
			Path tmp = Files.createTempFile("adjustlinenumbers", "jar");
			tmp.toFile().deleteOnExit();

			try (JarFile jarFile = new JarFile(input.toFile());
				 JarOutputStream outputJar = new JarOutputStream(Files.newOutputStream(tmp.toFile().toPath()))) {

				Enumeration<JarEntry> entries = jarFile.entries();

				while (entries.hasMoreElements()) {
					JarEntry entry = entries.nextElement();
					String entryName = entry.getName();
					if (entryName.toUpperCase().endsWith(".SF") || entryName.toUpperCase().endsWith(".DSA")
							|| entryName.toUpperCase().endsWith(".RSA")) {
						// Skip signatures
						continue;
					}

					// Note that although we don't modify the manifest file, java seems to be happy
					// even when there are hashes inside it as long as there is no corresponding public key

					JarEntry newEntry = new JarEntry(entry.getName());
					outputJar.putNextEntry(newEntry);

					if (!entry.isDirectory()) {
						try (InputStream is = jarFile.getInputStream(entry)) {
							if (entryName.endsWith(".class")) {
								instrument(is, outputJar);
							} else {
								IOUtils.copy(is, outputJar);
							}
						}
					}
				}
			} catch (Exception e) {
				Files.deleteIfExists(tmp);
				System.err.println("Error reading JAR file");
				e.printStackTrace();
				System.exit(2);
			}
			Files.deleteIfExists(output);
			FileUtils.moveFile(tmp.toFile(), output.toFile());
		} else if(input.getFileName().toString().toLowerCase().endsWith("modules")) {

			boolean failed = false;
			Path tmpDir = Files.createTempDirectory("adjustlinenumbers");
			Path tmpModulesFile = tmpDir.getParent().resolve("adjustlinenumbers_output_" + System.nanoTime());

			Class<?> classResourcePoolManager = Class.forName("jdk.tools.jlink.internal.ResourcePoolManager");
			Object poolMgr = classResourcePoolManager
					.getConstructor()
					.newInstance();

			// 2. Cache reflection lookups for adding entries to the pool manager
			Class<?> classResourcePoolEntry = Class.forName("jdk.tools.jlink.plugin.ResourcePoolEntry");
			Method methodCreateEntry = classResourcePoolEntry.getDeclaredMethod("create", String.class, byte[].class);
			Method methodAddPoolEntry = classResourcePoolManager.getDeclaredMethod("add", classResourcePoolEntry);

			Class<?> classImageFileCreator = Class.forName("jdk.tools.jlink.internal.ImageFileCreator");
			Class<?> classBasicImageWriter = Class.forName("jdk.tools.jlink.internal.BasicImageWriter");
			Class<?> classPluginsConfiguration =  Class.forName("jdk.tools.jlink.internal.Jlink$PluginsConfiguration");
			Class<?> classImagePluginConfiguration =  Class.forName("jdk.tools.jlink.internal.ImagePluginConfiguration");
			Method methodParseConfiguration = classImagePluginConfiguration.getDeclaredMethod("parseConfiguration", classPluginsConfiguration);

			Class<?> classImagePluginStack =  Class.forName("jdk.tools.jlink.internal.ImagePluginStack");

			Method methodGenerateJImage = classImageFileCreator.getDeclaredMethod(
					"generateJImage",
					classResourcePoolManager,
					classBasicImageWriter,
					classImagePluginStack,
					DataOutputStream.class,
					boolean.class
			);

			Map<String, String> env = Map.of("java.home", input.getParent().getParent().toString());

			// Open a new instance of the JRT FileSystem pointed to the alternative JDK home
			try (FileSystem jrtfs = FileSystems.newFileSystem(URI.create("jrt:/"), env)) {
				Path modulesRoot = jrtfs.getPath("/modules");

				try (Stream<Path> stream = Files.walk(modulesRoot)) {
					stream.forEach(jrtPath -> {
						try {
							if (Files.isDirectory(jrtPath)) return;

							// Retain the clean, original virtual resource path identifier
							String resourcePath = jrtPath.toString().substring("/modules".length());

							try (InputStream is = Files.newInputStream(jrtPath)) {
								byte[] originalBytes = is.readAllBytes();

								String fileName = jrtPath.getFileName().toString();
								byte[] processedBytes = null;

								// Intercept and instrument directly in-memory
								if (fileName.endsWith(".class") && !fileName.equals("module-info.class")) {
									// Wrap your instrumenter to handle byte inputs/outputs cleanly
									java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream();
									instrument(new ByteArrayInputStream(originalBytes), baos);
									processedBytes = baos.toByteArray();
								} else {
									// module-info.class and resources that are not class files are copied unchanged
									processedBytes = originalBytes;
								}

								// Wrap into an official ResourcePoolEntry and register it to the pool manager
								Object entry = methodCreateEntry.invoke(null, resourcePath, processedBytes);
								methodAddPoolEntry.invoke(poolMgr, entry);
							}

						} catch (IOException e) {
							throw new RuntimeException(e);
						} catch (InvocationTargetException e) {
                            throw new RuntimeException(e);
                        } catch (IllegalAccessException e) {
                            throw new RuntimeException(e);
                        }
                    });
				}

				Object basicImgWriter = classBasicImageWriter.getConstructor().newInstance();
				Object pluginConfig = classPluginsConfiguration.getConstructor().newInstance();
				Object imagePluginStack = methodParseConfiguration.invoke(null, pluginConfig);

				try (OutputStream fos = Files.newOutputStream(tmpModulesFile);
					 BufferedOutputStream bos = new BufferedOutputStream(fos);
					 DataOutputStream dataOutputStream = new DataOutputStream(bos)) {

					methodGenerateJImage.setAccessible(true);
					// false: do not generate the files of a linkable runtime (JEP 493) anew; the image already
					// contains them (jdk.jlink/jdk/tools/jlink/internal/runtimelink/*), they were copied above
					methodGenerateJImage.invoke(null, poolMgr, basicImgWriter, imagePluginStack, dataOutputStream, false);
				}

//				Class<?> classResourcePool = Class.forName("jdk.tools.jlink.plugin.ResourcePool");
//				Method methodResourcePoolManagerGetResourcePool = classResourcePoolManager.getDeclaredMethod("resourcePool");
//				Method methodImagePluginStackVisit = classImagePluginStack.getDeclaredMethod("visitResources", classResourcePoolManager);
//				Method methodStoreFiles = classImagePluginStack.getDeclaredMethod("storeFiles", classResourcePool, classResourcePool, classBasicImageWriter);
//				methodStoreFiles.setAccessible(true);
//
//				Object basicImgWriter = classBasicImageWriter.getConstructor().newInstance();
//				Object pluginConfig = classPluginsConfiguration.getConstructor().newInstance();
//				Object imagePluginStack = methodParseConfiguration.invoke(null, pluginConfig);
//
//				Object originalPool = methodResourcePoolManagerGetResourcePool.invoke(poolMgr);
//				Object outputPool = methodImagePluginStackVisit.invoke(imagePluginStack, poolMgr);
//
//				try (OutputStream fos = Files.newOutputStream(tmpModulesFile);
//					 BufferedOutputStream bos = new BufferedOutputStream(fos);
//					 DataOutputStream dataOutputStream = new DataOutputStream(bos)) {
//
//					// Pass the target stream to the plugin stack so the writer knows where to output
//					Method methodSetOutputStream = classImagePluginStack.getDeclaredMethod("setOutputStream", DataOutputStream.class);
//					methodSetOutputStream.setAccessible(true);
//					methodSetOutputStream.invoke(imagePluginStack, dataOutputStream);
//
//					// Write the raw jimage table and resource contents
//					methodStoreFiles.invoke(imagePluginStack, originalPool, outputPool, basicImgWriter);
//				}



//							// Strip the leading "/modules" from the virtual path
//							Path relativePath = modulesRoot.relativize(jrtPath);
//							Path destinationPath = tmpDir.resolve(relativePath.toString());
//
//							if (!Files.isDirectory(jrtPath)) {
//								if (!Files.exists(destinationPath.getParent())) {
//									Files.createDirectories(destinationPath.getParent());
//								}
//
//								try (InputStream inputStream = Files.newInputStream(jrtPath);
//								     OutputStream outputStream = Files.newOutputStream(destinationPath)) {
//
//									String fileName = jrtPath.getFileName().toString();
//									if (fileName.equals("module-info.class")) {
//										// Strip ModuleHashes manually to avoid ASM corrupting the strict constant pool layout
//										byte[] original = inputStream.readAllBytes();
//										byte[] stripped = stripModuleHashes(original);
//										outputStream.write(stripped);
//									} else if (fileName.endsWith(".class") && fileName.equals("module-info.class")) {
//										instrument(inputStream, outputStream);
//									} else {
//										IOUtils.copy(inputStream, outputStream);
//									}
//								}
//							}


//				Path newImagePath = tmpModulesFile;
//				Path originalImagePath = tmpDir;
//
//				final Set archives = new HashSet();
//
//				if (!Files.isDirectory(originalImagePath)) {
//					throw new IOException("Not a directory");
//				}
//
//				Class classDirArchive =  Class.forName("jdk.tools.jlink.internal.DirArchive");
//				Constructor constructorDirArchive = classDirArchive.getConstructor(Path.class, String.class);
//				Files.walk(originalImagePath, 1).forEach((p) -> {
//					if (!originalImagePath.equals(p)) {
//						if (Files.isDirectory(p)) {
//							try {
//								System.out.println(p.getFileName());
//								Object archive = constructorDirArchive.newInstance(p,p.getFileName().toString());
//								archives.add(archive);
//							} catch (Exception e) {
//								e.printStackTrace();
//							}
//						}
//					}
//				});
//
//				Set archives2 = Collections.unmodifiableSet(archives);
//
//				// PluginsConfiguration pluginConfig = new Jlink.PluginsConfiguration(plugins, null, null)
//				// PluginsConfiguration pluginConfig = new Jlink.PluginsConfiguration()
//				Class<?> classPluginsConfiguration =  Class.forName("jdk.tools.jlink.internal.Jlink$PluginsConfiguration");
//				Constructor constructorPluginsConfiguration = classPluginsConfiguration.getConstructor();
//				Object pluginConfig = constructorPluginsConfiguration.newInstance();
//
//				// ImagePluginStack imagePluginStack = ImagePluginConfiguration.parseConfiguration(pluginConfig);
//				Class<?> classImagePluginConfiguration =  Class.forName("jdk.tools.jlink.internal.ImagePluginConfiguration");
//				Method methodParseConfiguration = classImagePluginConfiguration.getDeclaredMethod("parseConfiguration", classPluginsConfiguration);
//				Object imagePluginStack = methodParseConfiguration.invoke(null, pluginConfig);
//
//				Class<?> classImageFileCreator = Class.forName("jdk.tools.jlink.internal.ImageFileCreator");
//				Class<?> classImagePluginStack = Class.forName("jdk.tools.jlink.internal.ImagePluginStack");
//
//				// Signature: recreateJimage(Path output, Set<Archive> archives, ImagePluginStack pluginStack, Map<String, String> release)
//				Method methodRecreateJimage = classImageFileCreator.getDeclaredMethod(
//						"recreateJimage",
//						Path.class,
//						Set.class,
//						classImagePluginStack,
//						boolean.class
//				);
//
//				Object o = methodRecreateJimage.invoke(null, new Object[] {
//						newImagePath,
//						archives2,
//						imagePluginStack,
//						true
//				});
//
//				System.out.println("Done");

				Files.deleteIfExists(output);
				FileUtils.moveFile(tmpModulesFile.toFile(), output.toFile());

			}  catch (Exception e) {
				System.err.println("Error reading jrt image");
				e.printStackTrace();
				failed = true;
			} finally {
				FileUtils.deleteDirectory(tmpDir.toFile());
				Files.deleteIfExists(tmpModulesFile);
			}
			if (failed) {
				System.exit(2);
			}


		} else {
			System.err.println("Unrecognized input file. Must be classfile, jar, or jrt image.");
			System.exit(1);
		}

	}


	private static void instrument(InputStream in, OutputStream os) throws IOException {
		ByteArrayOutputStream bos = new ByteArrayOutputStream();
		IOUtils.copy(in, bos);
		byte[] b = bos.toByteArray();
		bos = new ByteArrayOutputStream();
		doInstrument(new ByteArrayInputStream(b), bos);
		// we need two iterations since the ASM output from the first time is not entirely identical due to added labels!
		ByteArrayOutputStream bos2 = new ByteArrayOutputStream();
		doInstrument(new ByteArrayInputStream(bos.toByteArray()), bos2);
		os.write(bos2.toByteArray());
	}

//	private static void debug(String debugName, byte[] byteArray) throws IOException {
//		ClassReader reader = new ClassReader(new ByteArrayInputStream(byteArray));
//
//		ClassNode classNode = new ClassNode();
//		reader.accept(classNode, ClassReader.EXPAND_FRAMES);
//		ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
//		ClassVisitor cv = new ClassVisitor(Opcodes.ASM9, cw) {
//			@Override
//			public MethodVisitor visitMethod(int access, String name, String descriptor, String signature,
//					String[] exceptions) {
//				MethodVisitor mv = super.visitMethod(access, name, descriptor, signature, exceptions);
//
//				return new DebugMethodVisitor(mv, classNode.name, name, debugName);
//			}
//		};
//
//		reader.accept(cv, ClassReader.EXPAND_FRAMES);
//	}

	private static void doInstrument(InputStream in, OutputStream os) throws IOException {
		AtomicInteger offset = new AtomicInteger();
		ClassReader reader = new ClassReader(in) {

			@Override
			protected void readBytecodeInstructionOffset(int bytecodeOffset) {
				offset.set(bytecodeOffset);
			}

		};

		ClassNode classNode = new ClassNode();
		reader.accept(classNode, ClassReader.EXPAND_FRAMES);
		ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
		ClassVisitor cv = new ClassVisitor(Opcodes.ASM9, cw) {
			@Override
			public MethodVisitor visitMethod(int access, String name, String descriptor, String signature,
					String[] exceptions) {
				MethodVisitor mv = super.visitMethod(access, name, descriptor, signature, exceptions);

				return new MethodVisitor(Opcodes.ASM9, mv) {
					private Label label = null;

					@Override
					public void visitLineNumber(int line, Label start) {
					}

					@Override
					public void visitLabel(Label label) {
						super.visitLabel(label);
						this.label = label;
					}

					private void updateInstructionPC() {
						try {
							int o = offset.get();
							if (label == null) {
								label = new Label();
								super.visitLabel(label);
							} else {
								o = label.getOffset();
							}
							o++;
							super.visitLineNumber(o, label);
							label = null;
						} catch (IllegalStateException e) {
							e.printStackTrace();
							System.exit(3);
						}
					}

					@Override
					public void visitInsn(int opcode) {
						updateInstructionPC();
						super.visitInsn(opcode);
					}

					@Override
					public void visitIntInsn(int opcode, int operand) {
						updateInstructionPC();
						super.visitIntInsn(opcode, operand);
					}

					@Override
					public void visitVarInsn(int opcode, int varIndex) {
						updateInstructionPC();
						super.visitVarInsn(opcode, varIndex);
					}

					@Override
					public void visitTypeInsn(int opcode, String type) {
						updateInstructionPC();
						super.visitTypeInsn(opcode, type);
					}

					@Override
					public void visitFieldInsn(int opcode, String owner, String name, String descriptor) {
						updateInstructionPC();
						super.visitFieldInsn(opcode, owner, name, descriptor);
					}

					@Override
					public void visitMethodInsn(int opcode, String owner, String name, String descriptor,
							boolean isInterface) {
						updateInstructionPC();
						super.visitMethodInsn(opcode, owner, name, descriptor, isInterface);
					}

					@Override
					public void visitJumpInsn(int opcode, Label label) {
						updateInstructionPC();
						super.visitJumpInsn(opcode, label);
					}

					@Override
					public void visitLdcInsn(Object value) {
						updateInstructionPC();
						super.visitLdcInsn(value);
					}

					@Override
					public void visitIincInsn(int varIndex, int increment) {
						updateInstructionPC();
						super.visitIincInsn(varIndex, increment);
					}

					@Override
					public void visitTableSwitchInsn(int min, int max, Label dflt, Label... labels) {
						updateInstructionPC();
						super.visitTableSwitchInsn(min, max, dflt, labels);
					}

					@Override
					public void visitLookupSwitchInsn(Label dflt, int[] keys, Label[] labels) {
						updateInstructionPC();
						super.visitLookupSwitchInsn(dflt, keys, labels);
					}

					@Override
					public void visitMultiANewArrayInsn(String descriptor, int numDimensions) {
						updateInstructionPC();
						super.visitMultiANewArrayInsn(descriptor, numDimensions);
					}

					@Override
					public void visitInvokeDynamicInsn(String name, String descriptor, Handle bootstrapMethodHandle,
							Object... bootstrapMethodArguments) {
						updateInstructionPC();
						super.visitInvokeDynamicInsn(name, descriptor, bootstrapMethodHandle, bootstrapMethodArguments);
					}
				};
			}
		};

		reader.accept(cv, ClassReader.EXPAND_FRAMES);
		os.write(cw.toByteArray());

	}
}