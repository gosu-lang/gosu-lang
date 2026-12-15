/*
 * Copyright 2026 Guidewire Software, Inc.
 */

package gw.lang.gosuc.cli;

import gw.internal.ext.com.beust.jcommander.JCommander;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.stream.Collectors;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Unit tests for the parts of gosuc's parallel compilation that start no process: the {@code -par-factor} and
 * {@code -min-par-files} options, and how {@link CommandLineCompiler#gosucSplitArgumentFiles} splits the
 * argument file of a compilation into one argument file per child compiler.
 */
public class ParallelCompilationTest
{
  private static final List<String> OPTIONS = Arrays.asList( "-classpath", "a.jar:b.jar", "-d", "out", "-sourcepath", "src", "-nowarn" );

  @Rule
  public TemporaryFolder tempFolder = new TemporaryFolder();

  @Test
  public void testParallelCompilationIsOffByDefault()
  {
    CommandLineOptions options = parse( "A.gs" );

    assertEquals( 1, options.getParFactor() );
    assertEquals( 200, options.getMinParFiles() );
  }

  @Test
  public void testParFactorAndMinParFilesAreReadFromTheCommandLine()
  {
    CommandLineOptions options = parse( "-par-factor", "4", "-min-par-files", "50", "A.gs" );

    assertEquals( 4, options.getParFactor() );
    assertEquals( 50, options.getMinParFiles() );
  }

  @Test
  public void testSplitCutsTheSourcesIntoEqualRunsInOrder() throws IOException
  {
    List<String> sources = sources( 6 );
    Path argFile = writeArgFile( "\n", parFactor( 3 ), sources );

    List<String> parts = CommandLineCompiler.gosucSplitArgumentFiles( 3, argFile.toString(), sources );

    assertEquals( Arrays.asList( argFile + ".part0", argFile + ".part1", argFile + ".part2" ), parts );
    assertEquals( concat( OPTIONS, sources.subList( 0, 2 ) ), arguments( parts.get( 0 ) ) );
    assertEquals( concat( OPTIONS, sources.subList( 2, 4 ) ), arguments( parts.get( 1 ) ) );
    assertEquals( concat( OPTIONS, sources.subList( 4, 6 ) ), arguments( parts.get( 2 ) ) );
  }

  @Test
  public void testSplitGivesTheRemainderToTheLastPart() throws IOException
  {
    List<String> sources = sources( 8 );
    Path argFile = writeArgFile( "\n", parFactor( 3 ), sources );

    List<String> parts = CommandLineCompiler.gosucSplitArgumentFiles( 3, argFile.toString(), sources );

    assertEquals( concat( OPTIONS, sources.subList( 0, 2 ) ), arguments( parts.get( 0 ) ) );
    assertEquals( concat( OPTIONS, sources.subList( 2, 4 ) ), arguments( parts.get( 1 ) ) );
    assertEquals( concat( OPTIONS, sources.subList( 4, 8 ) ), arguments( parts.get( 2 ) ) );
  }

  @Test
  public void testAChildReadingAPartCompilesSeriallyWithTheSameOptions() throws IOException
  {
    List<String> sources = sources( 4 );
    List<String> options = new ArrayList<>( parFactor( 2 ) );
    options.addAll( Arrays.asList( "-min-par-files", "1", "-maxerrs", "7" ) );
    Path argFile = writeArgFile( "\n", options, sources );

    List<String> parts = CommandLineCompiler.gosucSplitArgumentFiles( 2, argFile.toString(), sources );

    // -par-factor has to go: a child that still had it would split its part again.
    CommandLineOptions child = parse( "@" + parts.get( 1 ) );
    assertEquals( 1, child.getParFactor() );
    assertEquals( "a.jar:b.jar", child.getClasspath() );
    assertEquals( "out", child.getDestDir() );
    assertEquals( "src", child.getSourcepath() );
    assertTrue( child.isNoWarn() );
    assertEquals( 7, child.getMaxErrs() );
    assertEquals( sources.subList( 2, 4 ), child.getSourceFiles() );
  }

  @Test
  public void testParFactorIsRemovedFromAnArgumentFileWithWindowsLineEndings() throws IOException
  {
    // Files.write ends each line with the platform separator, so this is what the Gradle plugin writes on Windows.
    List<String> sources = sources( 4 );
    Path argFile = writeArgFile( "\r\n", parFactor( 2 ), sources );

    List<String> parts = CommandLineCompiler.gosucSplitArgumentFiles( 2, argFile.toString(), sources );

    assertEquals( concat( OPTIONS, sources.subList( 0, 2 ) ), arguments( parts.get( 0 ) ) );
    assertEquals( concat( OPTIONS, sources.subList( 2, 4 ) ), arguments( parts.get( 1 ) ) );
  }

  @Test
  public void testSplitOverwritesThePartsOfAnEarlierRun() throws IOException
  {
    List<String> sources = sources( 8 );
    Path argFile = writeArgFile( "\n", parFactor( 2 ), sources );
    CommandLineCompiler.gosucSplitArgumentFiles( 2, argFile.toString(), sources );

    List<String> fewer = sources.subList( 0, 2 );
    writeArgFile( "\n", parFactor( 2 ), fewer );
    List<String> parts = CommandLineCompiler.gosucSplitArgumentFiles( 2, argFile.toString(), fewer );

    assertEquals( concat( OPTIONS, fewer.subList( 0, 1 ) ), arguments( parts.get( 0 ) ) );
    assertEquals( concat( OPTIONS, fewer.subList( 1, 2 ) ), arguments( parts.get( 1 ) ) );
  }

  @Test
  public void testSplitReturnsNoPartsWhenTheArgumentFileCannotBeRead()
  {
    Path missing = tempFolder.getRoot().toPath().resolve( "missing.args" );

    List<String> parts = CommandLineCompiler.gosucSplitArgumentFiles( 2, missing.toString(), sources( 4 ) );

    assertEquals( Collections.emptyList(), parts );
    assertFalse( Files.exists( missing.resolveSibling( "missing.args.part0" ) ) );
  }

  @Test
  public void testSplitReturnsNoPartsWhenThereAreNoSources() throws IOException
  {
    Path argFile = writeArgFile( "\n", parFactor( 2 ), Collections.emptyList() );

    List<String> parts = CommandLineCompiler.gosucSplitArgumentFiles( 2, argFile.toString(), Collections.emptyList() );

    assertEquals( Collections.emptyList(), parts );
    assertFalse( Files.exists( Path.of( argFile + ".part0" ) ) );
  }

  /**
   * {@link #OPTIONS} followed by {@code -par-factor} with the given value, as the argument file of a parallel compilation has them.
   */
  private static List<String> parFactor( int parFactor )
  {
    return concat( OPTIONS, Arrays.asList( "-par-factor", String.valueOf( parFactor ) ) );
  }

  private static List<String> sources( int count )
  {
    List<String> sources = new ArrayList<>();
    for( int i = 0; i < count; i++ )
    {
      sources.add( "/src/pkg/Class" + i + ".gs" );
    }
    return sources;
  }

  private static List<String> concat( List<String> first, List<String> second )
  {
    List<String> all = new ArrayList<>( first );
    all.addAll( second );
    return all;
  }

  /**
   * Writes an argument file the way the build plugins do: the options, then the sources, one argument per line.
   */
  private Path writeArgFile( String lineSeparator, List<String> options, List<String> sources ) throws IOException
  {
    Path argFile = tempFolder.getRoot().toPath().resolve( "gosuc.args" );
    String content = concat( options, sources ).stream().map( argument -> argument + lineSeparator ).collect( Collectors.joining() );
    Files.write( argFile, content.getBytes( StandardCharsets.UTF_8 ) );
    return argFile;
  }

  /**
   * The arguments a part file holds, read the way gosuc reads an argument file: one per line, skipping empty lines.
   */
  private static List<String> arguments( String partFile ) throws IOException
  {
    return Files.readAllLines( Path.of( partFile ) ).stream().filter( line -> !line.isEmpty() ).collect( Collectors.toList() );
  }

  private static CommandLineOptions parse( String... args )
  {
    CommandLineOptions options = new CommandLineOptions();
    JCommander.newBuilder().addObject( options ).args( args ).build();
    return options;
  }
}
