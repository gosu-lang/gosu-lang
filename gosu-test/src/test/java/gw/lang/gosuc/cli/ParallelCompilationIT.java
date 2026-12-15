/*
 * Copyright 2026 Guidewire Software, Inc.
 */

package gw.lang.gosuc.cli;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * End-to-end tests for {@code gosuc -par-factor}: the source files are compiled by several child compiler
 * processes, and the result has to be what one process compiling all of them produces.
 *
 * <p>The children write straight to this JVM's standard output, not to {@link System#out}, so a test sees only
 * what the parent prints. What the children did is judged from the files they wrote and from the exit code.
 *
 * <p>Runs under failsafe, in its own JVM, because the serial compiles it compares against initialize gosuc
 * in-process, and gosuc refuses to initialize in a JVM where the Gosu runtime is already up, as it is in the
 * surefire JVM once any harness-based test has run.
 */
public class ParallelCompilationIT
{
  private static final String STARTING_PARALLEL = "Starting gosuc parallel compilation";

  @Rule
  public TemporaryFolder tempFolder = new TemporaryFolder();

  /**
   * Sources that refer to each other across packages, so that with three children each one compiles against types
   * another one compiles. {@code MathUtil} does integer arithmetic, which compiles differently under
   * {@code -DcheckedArithmetic=true}: the test JVM is started with it, so the class files match those of a serial
   * compile only if the children are started with the parent's JVM arguments.
   */
  private static final String[] SOURCES = {
    "app/Main.gs",
    "package app\n" +
    "uses app.model.Circle\n" +
    "uses app.model.Shape\n" +
    "uses app.model.Square\n" +
    "uses app.report.Report\n" +
    "class Main {\n" +
    "  static function run() : String {\n" +
    "    var shapes : List<Shape> = { new Circle( 2 ), new Square( 3 ).scale() }\n" +
    "    return new Report<Shape>( shapes ).render( \\ s -> s.describe() )\n" +
    "  }\n" +
    "}\n",

    "app/model/Circle.gs",
    "package app.model\n" +
    "uses app.util.MathUtil\n" +
    "class Circle implements Shape {\n" +
    "  var _radius : int\n" +
    "  construct( radius : int ) { _radius = radius }\n" +
    "  override property get Area() : int { return MathUtil.PI_TIMES_100 * MathUtil.square( _radius ) / 100 }\n" +
    "  override function scale( factor : int = 2 ) : Shape { return new Circle( _radius * factor ) }\n" +
    "  class Sector {\n" +
    "    function area( parts : int ) : int { return outer.Area / parts }\n" +
    "  }\n" +
    "}\n",

    "app/model/Shape.gs",
    "package app.model\n" +
    "interface Shape {\n" +
    "  property get Area() : int\n" +
    "  function scale( factor : int = 2 ) : Shape\n" +
    "}\n",

    "app/model/Square.gs",
    "package app.model\n" +
    "uses app.util.MathUtil\n" +
    "class Square implements Shape {\n" +
    "  var _side : int\n" +
    "  construct( side : int ) { _side = side }\n" +
    "  override property get Area() : int { return MathUtil.square( _side ) }\n" +
    "  override function scale( factor : int = 2 ) : Shape { return new Square( _side * factor ) }\n" +
    "}\n",

    "app/report/Report.gs",
    "package app.report\n" +
    "uses app.model.Shape\n" +
    "class Report<T extends Shape> {\n" +
    "  var _items : List<T>\n" +
    "  construct( items : List<T> ) { _items = items }\n" +
    "  function render( line( item : T ) : String ) : String {\n" +
    "    return _items.map( \\ item -> line( item ) ).join( \", \" )\n" +
    "  }\n" +
    "}\n",

    "app/util/MathUtil.gs",
    "package app.util\n" +
    "class MathUtil {\n" +
    "  public static final var PI_TIMES_100 : int = 314\n" +
    "  static function square( n : int ) : int { return n * n }\n" +
    "}\n",

    "app/util/ShapeEnhancement.gsx",
    "package app.util\n" +
    "uses app.model.Shape\n" +
    "enhancement ShapeEnhancement : Shape {\n" +
    "  function describe() : String { return this.IntrinsicType.RelativeName + \" of area \" + this.Area }\n" +
    "}\n",
  };

  @Test
  public void testParallelCompileWritesTheSameFilesAsASerialCompile() throws IOException
  {
    List<Path> sources = writeSources( SOURCES );

    Run serial = gosucWithArgFile( "serial", sources );
    Run parallel = gosucWithArgFile( "parallel", sources, "-par-factor", "3", "-min-par-files", "1" );

    assertEquals( serial.output, 0, serial.exitCode );
    assertFalse( serial.output, serial.output.contains( STARTING_PARALLEL ) );
    assertTrue( serial.output, serial.output.contains( "Number of compiled files: 7" ) );
    assertEquals( parallel.output, 0, parallel.exitCode );
    assertTrue( parallel.output, parallel.output.contains( STARTING_PARALLEL + " for 7 files, number of processes: 3" ) );

    Map<String, byte[]> expected = filesUnder( serial.outDir );
    Map<String, byte[]> actual = filesUnder( parallel.outDir );
    assertTrue( expected.keySet().toString(), expected.containsKey( "app/model/Circle$Sector.class" ) );
    assertEquals( expected.keySet(), actual.keySet() );
    for( Map.Entry<String, byte[]> file : expected.entrySet() )
    {
      assertArrayEquals( file.getKey(), file.getValue(), actual.get( file.getKey() ) );
    }
  }

  @Test
  public void testCompileErrorInOneChildFailsTheBuildWithoutStoppingTheOthers() throws IOException
  {
    List<String> pathsAndSources = new ArrayList<>( Arrays.asList( SOURCES ) );
    pathsAndSources.add( "app/util/Wrong.gs" );
    pathsAndSources.add( "package app.util\n" +
                         "class Wrong {\n" +
                         "  function broken() : int { return \"not an int\" }\n" +
                         "}\n" );
    List<Path> sources = writeSources( pathsAndSources.toArray( new String[0] ) );

    // Eight sources in three parts: Wrong.gs is the last one, so it goes to the third child.
    Run parallel = gosucWithArgFile( "parallel", sources, "-par-factor", "3", "-min-par-files", "1" );

    assertEquals( parallel.output, 1, parallel.exitCode );
    Map<String, byte[]> written = filesUnder( parallel.outDir );
    assertFalse( written.keySet().toString(), written.containsKey( "app/util/Wrong.class" ) );
    // The first two children compiled their parts, and the third one the rest of its own.
    assertTrue( written.keySet().toString(), written.containsKey( "app/Main.class" ) );
    assertTrue( written.keySet().toString(), written.containsKey( "app/model/Square.class" ) );
    assertTrue( written.keySet().toString(), written.containsKey( "app/util/MathUtil.class" ) );
  }

  @Test
  public void testParFactorIsRejectedWithIncremental() throws IOException
  {
    List<Path> sources = writeSources( SOURCES );
    Path depFile = tempFolder.getRoot().toPath().resolve( "deps.json" );
    String[] options = {"-par-factor", "3", "-min-par-files", "1", "-incremental", "-dependency-file", depFile.toString()};

    // However the arguments are given, and however many sources there are.
    Run withArgFile = gosucWithArgFile( "rejected", sources, options );
    Run onCommandLine = gosuc( "rejected", sources.subList( 0, 1 ), options );

    for( Run run : Arrays.asList( withArgFile, onCommandLine ) )
    {
      assertEquals( run.output, 1, run.exitCode );
      assertTrue( run.output, run.output.contains( "Incremental compilation cannot be run in parallel" ) );
    }
    assertFalse( Files.exists( tempFolder.getRoot().toPath().resolve( "rejected" ) ) );
    assertFalse( Files.exists( depFile ) );
  }

  @Test
  public void testCompileStaysSerialUnlessThereAreMoreSourcesThanMinParFiles() throws IOException
  {
    List<Path> sources = writeSources( SOURCES );

    Run atThreshold = gosucWithArgFile( "at-threshold", sources, "-par-factor", "3", "-min-par-files", "7" );
    Run aboveThreshold = gosucWithArgFile( "above-threshold", sources, "-par-factor", "3", "-min-par-files", "6" );

    assertEquals( atThreshold.output, 0, atThreshold.exitCode );
    assertFalse( atThreshold.output, atThreshold.output.contains( STARTING_PARALLEL ) );
    assertEquals( aboveThreshold.output, 0, aboveThreshold.exitCode );
    assertTrue( aboveThreshold.output, aboveThreshold.output.contains( STARTING_PARALLEL ) );
    assertEquals( filesUnder( atThreshold.outDir ).keySet(), filesUnder( aboveThreshold.outDir ).keySet() );
  }

  @Test
  public void testCompileStaysSerialWhenTheArgumentsAreNotInAnArgumentFile() throws IOException
  {
    List<Path> sources = writeSources( SOURCES );

    // The parallel compile splits the argument file, so without one there is nothing to split.
    Run onCommandLine = gosuc( "command-line", sources, "-par-factor", "3", "-min-par-files", "1" );

    assertEquals( onCommandLine.output, 0, onCommandLine.exitCode );
    assertFalse( onCommandLine.output, onCommandLine.output.contains( STARTING_PARALLEL ) );
    assertTrue( onCommandLine.output, onCommandLine.output.contains( "Number of compiled files: 7" ) );
  }

  /**
   * What one gosuc run printed in this JVM, its exit code, and the directory it compiled into.
   */
  private static final class Run
  {
    final int exitCode;
    final String output;
    final Path outDir;

    Run( int exitCode, String output, Path outDir )
    {
      this.exitCode = exitCode;
      this.output = output;
      this.outDir = outDir;
    }
  }

  /**
   * Writes the given sources, alternating relative path and content, under {@code src} and returns their paths.
   */
  private List<Path> writeSources( String... pathsAndSources ) throws IOException
  {
    Path srcDir = tempFolder.getRoot().toPath().resolve( "src" );
    List<Path> sources = new ArrayList<>();
    for( int i = 0; i + 1 < pathsAndSources.length; i += 2 )
    {
      Path file = srcDir.resolve( pathsAndSources[i] );
      Files.createDirectories( file.getParent() );
      Files.write( file, pathsAndSources[i + 1].getBytes( StandardCharsets.UTF_8 ) );
      sources.add( file );
    }
    return sources;
  }

  /**
   * The arguments of a gosuc run compiling {@code sources} into the directory {@code outName}: the options, then the sources.
   */
  private List<String> arguments( String outName, List<Path> sources, String... extraOptions )
  {
    List<String> args = new ArrayList<>();
    args.add( "-classpath" );
    args.add( System.getProperty( "java.class.path" ) );
    args.add( "-d" );
    args.add( tempFolder.getRoot().toPath().resolve( outName ).toString() );
    args.add( "-sourcepath" );
    args.add( tempFolder.getRoot().toPath().resolve( "src" ).toString() );
    args.addAll( Arrays.asList( extraOptions ) );
    for( Path source : sources )
    {
      args.add( source.toString() );
    }
    return args;
  }

  /**
   * Runs gosuc the way the build plugins do, with its arguments in an argument file, one per line.
   */
  private Run gosucWithArgFile( String outName, List<Path> sources, String... extraOptions ) throws IOException
  {
    Path argFile = tempFolder.getRoot().toPath().resolve( outName + ".args" );
    Files.write( argFile, arguments( outName, sources, extraOptions ), StandardCharsets.UTF_8 );
    return run( outName, Collections.singletonList( "@" + argFile ) );
  }

  /**
   * Runs gosuc with its arguments on the command line.
   */
  private Run gosuc( String outName, List<Path> sources, String... extraOptions )
  {
    return run( outName, arguments( outName, sources, extraOptions ) );
  }

  private Run run( String outName, List<String> args )
  {
    ByteArrayOutputStream captured = new ByteArrayOutputStream();
    PrintStream originalOut = System.out;
    PrintStream originalErr = System.err;
    try
    {
      System.setOut( new PrintStream( captured ) );
      System.setErr( new PrintStream( captured ) );
      int exitCode = CommandLineCompiler.runCompiler( args.toArray( new String[0] ) );
      System.out.flush();
      System.err.flush();
      return new Run( exitCode, captured.toString(), tempFolder.getRoot().toPath().resolve( outName ) );
    }
    finally
    {
      System.setOut( originalOut );
      System.setErr( originalErr );
    }
  }

  /**
   * Every file under {@code dir}, keyed by its path relative to it with {@code /} separators.
   */
  private static Map<String, byte[]> filesUnder( Path dir ) throws IOException
  {
    List<Path> files;
    try (Stream<Path> walk = Files.walk( dir ))
    {
      files = walk.filter( Files::isRegularFile ).collect( Collectors.toList() );
    }
    Map<String, byte[]> contents = new TreeMap<>();
    for( Path file : files )
    {
      contents.put( dir.relativize( file ).toString().replace( '\\', '/' ), Files.readAllBytes( file ) );
    }
    return contents;
  }
}
